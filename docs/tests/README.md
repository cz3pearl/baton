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
| 独立审查意见的处理记录，每次审查一份，如 `0.5.1-0.5.2.md` | `docs/tests/reviews/` |
| 设计阶段的核对工具：`casecheck.py`，参考实现 `reference_lex.py`（第 1 层词法）、`reference_syntax.py`（第 2 层句法）、`reference_model.py` 与 `reference_check.py`（第 3 层定义与检查）、`reference_db.py` 与 `reference_library.py`（第 4 层类型库）、`reference_link.py`（第 5 层链接）、`reference_src.py`、`reference_inst.py`、`reference_eval.py`、`reference_prob.py`、`reference_ai.py`（第 6 层运行原子及阶段 5–6 AI 调用契约）、`reference_render.py` 与 `reference_unit.py`（第 7 层运行单元 5.2–5.8、6.1–6.3）、`reference_run.py`（第 8 层实例与环节 5.1、5.8、6.1–6.4） | `docs/tests/tools/`（不是产品代码） |

`mvn test` 和验证台读的是同一份用例文件（计划五、1 原则 4）。

## 二、用例文件格式 `baton-cases/1`

一个用例组一个文件：

| 键 | 内容 |
|---|---|
| `format` | 固定为 `baton-cases/1` |
| `group` | 用例组，如 `TC-NAME` |
| `title` | 用例组的名称 |
| `spec_version` | 这组用例最后一次修订时依据的规范版本，如 `9.8`。规范升级时，内容不受影响的用例组不改这个版本号：它们在新版本下依然成立，由参考实现按当前版本全部通过来保证 |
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
- `error` 精确比较错误码。词法、句法、模型层的用例，每个只含一处毛病（TC-MODEL 的 ORDER 行除外：它专门测两处毛病同时出现时先报哪一处），所以错误码只区分“哪种写法不合法”，不区分具体原因。静态语义层的报错要精确到规则编号和定义位置，见第三节第 4 小节。
- 个别能力的 `ok` 不是直接给出结果，而是给出比较的方法，见第三节中该能力的说明（`model.roundtrip`、`db.roundtrip`）。
- 文件写法与交换格式相同：2 个空格缩进、UTF-8、中文不转义、LF、结尾一个换行。

## 三、能力与结果结构

能力的名字由“层.能力”组成。层与验证台的层级对应：`lex` 是第 1 层“词法”（计划 1.1），`syntax` 是第 2 层“句法”（计划 1.4、1.9），`model` 和 `check` 属于第 3 层“定义与检查”，分别是定义读写（计划 1.3）和静态检查（计划 1.5–1.8）；`db` 和 `library` 属于第 4 层“类型库”，分别是定义存取（计划 2.2）以及设计、版本与导入导出管理（计划 2.3–2.5、2.7）；`link` 属于第 5 层“链接”，包含单环节执行记录与全局标识、依赖树解析与链接校验、执行计划生成与快照读取（计划 3.1–3.3）；`src`、`inst`、`eval`、`prob`、`ai` 属于第 6 层“运行原子”，包含素材文档登记与出处定位、实例与字段提取结果存储、表达式求值、问题表配置与问题记录及 AI 调用框架（计划 4.1–4.6）；`unit` 属于第 7 层“运行单元”，包含值字段、复合字段、列表与引用、类型校验、实例重新生成、按值渲染、还原检查，以及缺失回查与推断、生成引导问题与影响范围判定（计划 5.2–5.8、6.1–6.3；含 `unit.lookup`、`unit.guide_question`、`unit.impact_scope`）；`run` 属于第 8 层“实例与环节”，包含执行器骨架调度、单环节抽取闭环端到端执行，以及用户引导回答、整单记为暂缺、带影响范围判定回答与暂缺人工确认完结（计划 5.1、5.8、6.1–6.4；含 `run.answer_local`、`run.mark_missing_temp`、`run.answer_with_impact`、`run.confirm_missing_temp`）。后续用例组新增的能力，在本节补充。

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
| 集合 | `{"literal": "set", "value": 与 lex.literal 的集合结果相同}` | `{"研发"}` → `{"literal": "set", "value": {"element_kind": "text", "elements": [{"value": "研发"}]}}` |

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
| `model.roundtrip` | `{"sample": 文件名}`、`{"package": 一个包}` 或 `{"text": 原文}` | 读入再写出的文本，比较方法见下 | 见下 |
| `model.catalog_lookup` | `{"load": [文件名…], "name": 类型全名}` | `{"status": "内置"或"草稿"}` | `TYPE_INVALID`（不是合法的类型全名）、`TYPE_NOT_FOUND` |

- `sample` 指交换格式的样例文件，位于 `docs/design/types/`。测试代码从工作目录向上找到含有 `docs/design/types/` 的目录，即仓库根目录。
- `package` 是写在用例里的一个包。它对应的原文，是把它按交换格式第八节的写法打印出来（键按用例文件中的顺序）。
- `text` 直接给出原文，用来考读入宽松（缩进、换行符）和原文层面的错误（不是合法的 JSON、同一对象里键重复）。
- `model.roundtrip` 的 `ok` 写成 `{"text_of": "input"}` 或 `{"text_of": 用例编号}`：写出的文本必须与本用例输入的原文、或指定用例输入的原文逐字相同。前者检查往返不变；后者用于“键的顺序不同也能读入，写出时按规范顺序”。
- 模型只做格式层面的检查（交换格式第七节第 1 条），不解析表达式、定义句、传参的值，也不做静态语义检查。
- 内存目录里只有读入的内置类型和草稿，没有已定稿的版本，所以带版本的全名一律找不到。

`model.roundtrip` 的错误码：

| 错误码 | 什么时候 |
|---|---|
| `FORMAT_UNSUPPORTED` | `format` 不是 `baton-types/2`；或 `language_version` 的主版本与当前不同、或高于当前版本（当前为 9.15） |
| `FORMAT_KEY_MISSING` | 缺少不论其他键取什么值都必须写的键 |
| `FORMAT_KEY_UNKNOWN` | 出现了不论其他键取什么值都不该有的键（如参数写 `list_spec`） |
| `FORMAT_STRUCTURE_INVALID` | 结构不对：原文不是合法的 JSON，或同一对象里有重复的键；该是对象或数组的地方不是；对象或数组为空；值为 null；条件键该写没写、不该写却写了（`design`、`value_types` 取决于 `package`，`list_spec` 取决于 `quantity`，`type` 与 `ref_target` 恰好写一个） |
| `FORMAT_VALUE_INVALID` | 值不对：该是字符串或整数的地方写成了别的类型（如数组、对象、布尔；null、空数组、空对象按结构报）；`language_version` 不是“主版本.次版本”的写法；`package`、数量、作用对象、写法不在规定范围；标识符、类型名、引用目标的写法不合法；名称、描述（包括设计的名称、说明）不合文本的规则：为空、只有空白、含控制字符或英文双引号；定义句、校验原文、传参的值为空、只有空白或含控制字符；项数不是非负整数；字段校验的作用对象与数量不符（非列表字段为“本身”，列表字段为“每项”或“整体”）；同一个包里全名重复；条目的全名不合要求（设计包中是不带版本的静态类型，内置包中是 `def/core/` 下的类型）；设计包中出现内置校验；内置校验的原文（校验的代码名）不合标识符的写法；类型校验的作用对象不是“本身”；参数的类型是动态类型 |

检查的顺序：原文不是合法的 JSON、同一对象里有重复的键，读入时就报 `FORMAT_STRUCTURE_INVALID`。之后从外层往里，每个对象按下面四步检查，报最先查到的一处：

1. **结构**：对象不为空；每个值不为 null、空数组、空对象；该是对象或数组的键（如 `types`、`fields`、`list_spec`、`arguments`）确实是。不对的报 `FORMAT_STRUCTURE_INVALID`。
2. **无条件键**：先查不该有的键（`FORMAT_KEY_UNKNOWN`），再查缺少的键（`FORMAT_KEY_MISSING`）。“无条件”指不论别的键取什么值都必须写、都不该写；决定条件键的键（`package`、`quantity`）本身也在这一步查有没有。
3. **决定条件键的取值，再查条件键**：外层先查 `format`、`language_version`、`package` 的取值，字段先查 `quantity` 的取值，各报对应的错误码；通过后，查条件键该不该写（外层的 `design`、`value_types`；字段的 `list_spec`，以及 `type` 与 `ref_target` 恰好写一个），不对的报 `FORMAT_STRUCTURE_INVALID`。
4. **其余的值**：先查本对象其余的值；再按规范写法的键序（交换格式第三、四节）和数组的先后，逐个进入下层对象，每个下层对象同样按这四步查完，再查下一个。同一个包里全名重复，在全部条目都查完之后最后查。

一处毛病同时符合两行时，取先查到的一步。例如：值为 null 报 `FORMAT_STRUCTURE_INVALID`，不按这个键的取值规则报；空对象报 `FORMAT_STRUCTURE_INVALID`，不报它缺的键；缺少 `package` 却写了 `design`，报 `FORMAT_KEY_MISSING`；`package` 写错时报 `FORMAT_VALUE_INVALID`，不再判断 `design`、`value_types`；列表字段的 `quantity` 写成“多个”却带着 `list_spec`，报 `FORMAT_VALUE_INVALID`；列表字段缺 `quantity` 却带着 `list_spec`，报 `FORMAT_KEY_MISSING`。`format` 不是 `baton-types/2`（写成别的类型也算）一律报 `FORMAT_UNSUPPORTED`。

### 4. 静态检查（计划 1.5–1.8）

| 能力 | 输入 | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `check.design` | `{"sample": 文件名}`、`{"package": 设计包}` 或 `{"text": 原文}`；可以另加 `"finalized": [已定稿的版本…]` | `{"errors": [报错…]}`，没有报错时为空数组 | 与 `model.roundtrip` 相同：包不合格式时，不做静态检查，直接返回格式错误；包合格式但是内置包时，返回 `FORMAT_VALUE_INVALID`（只检查设计包） |

- 检查的对象是设计包中的全部草稿，每份草稿都检查完，不在第一处报错时停下；内置类型总是可用（读自 `docs/design/types/builtin.json`）。
- `finalized` 模拟类型库中已定稿的版本，供“设计之外的类型写带版本的全名”使用。每一项是一个类型条目，另加 `"version": 版本号`；它们本身不受检查。
- 每条报错是 `{"rule": 规则编号, "at": 定义位置}`。定义位置按规范一、3 的写法，草稿不带版本。清单按（规则编号，定义位置）排序；比较时不计顺序，但条数要一致：不多报，也不少报。

**每条规则报在哪里**（每违反一处报一条）：

| 规则 | 报在哪里 |
|---|---|
| S1 | 字段没写进定义句、出现不止一次、可为空的字段不在片段里：报在这个字段 `#字段`。字段出现次数不对时，不再检查它在不在片段里。<br>出现了不存在的标识符：每出现一次，报在 `#定义句` 一条。<br>片段里可为空的槽位不是恰好一个（没有，或多于一个）：每个片段报在 `#定义句` 一条。按片段里实际写出的槽位计，出现不止一次的字段照算；片段里有不存在的标识符时，不再检查这个片段的个数。<br>定义句不合句法：报在 `#定义句` 一条，不再做 S1 的其他检查 |
| S5、S6、S9、S16 | 这个字段 `#字段` |
| S7、S8、S10 | 这个传参 `#字段/传参$参数`。缺少的参数、不存在的参数，也按参数标识符报，每个参数一条。<br>同一参数传了多次（不论参数是否存在，也不论字段的类型有没有问题、是不是动态复合类型）：报 S7 一条，这些传参不再做其他检查（S7 的类型和数量、S8、S10）。<br>传参的值违反 S8 时，不再检查它的类型和数量；S7 的其他检查照做，所以同一个传参可以同时有 S7、S8 两条（如传了不存在的参数，值也不合规则）。<br>传参中写类型字面量，按 S8 报告（不能传类型本身） |
| S11 | 这条校验 `#类型校验n` 或 `#字段/字段校验n`；每一处看不到的名字报一条（自然语言校验也一样）。自然语言校验里有不成对或嵌套的花括号：这条校验另报一条 |
| S12 | 这条校验；每一个不合要求的条件报一条。表达式不合句法时，整条校验报一条。条件里有名字已按 S11 报告时，这个条件不再按 S12 检查；名字的类型无法确定（见下面“类型无法确定”一行，以及动态类型的来源已按 S16 报告）时，这个条件也不再按 S12 检查，“为空”也一样 |
| S15 | 这个参数 `#$参数` |
| S19 | 这个字段或参数。定义字段不是必填，报在这个定义字段；用它作类型的字段，另按 S16 报告 |
| S5、S7 与 S19、V3、S16 | 字段的类型违反 S19 或违反 V3（无法解析，或写了非最新版本）时，不再检查这个字段的描述（S5）。<br>字段的类型违反 S19、V3（无法解析，或写了非最新版本）、S16，是动态复合类型（S7 推迟到动态链接 D2），或动态类型的来源无从核对（见下面“类型无法确定”一行）时，不再检查它的传参的 S7：缺少的参数、不存在的参数、类型和数量都不查，只有“同一参数传了多次”照报；传参的来源（S8）照查。<br>传入值的类型无法确定（见下面“类型无法确定”一行，含违反 V3）或参数的类型违反 V3（无法解析，或写了非最新版本）时，不比较类型（数量照比） |
| 类型无法确定 | 这些成员的类型无法确定：类型违反 V3（无法解析，或写了非最新版本）的字段和参数；引用目标违反 S9 的引用字段（目标不存在、不是列表、不在它前面；目标本身是引用而那个引用违反 S9 的，也算）；引用目标合乎 S9、但被引用的列表（沿引用追到底）类型违反 V3（无法解析，或写了非最新版本）的引用字段；动态类型的来源路径经过上面这些成员的字段（它的来源无从核对，不报 S16，也分不清是动态值类型还是动态复合类型）。已定稿版本内部 V2 记下的旧版本合法，沿依赖树向下解析时照常按记下的版本号取，不算类型无法确定。<br>名字或传入值以它为终点时：S12 不检查这个条件，S7 不比较类型（数量照比）。<br>名字或传入值的路径经过它再往下取（如 `{a.b}`，a 的类型无法确定）时：先按 a 自身声明的数量判断，a 是列表（“每项”校验里的本字段除外）照报“不能穿过列表”，在 S16 的路径里 a 是可选照报“不能经过可选字段”；数量允许往下取的，后面的段无从核对：不报 S11、S8、S16，S7 的类型和数量都不比较，S12 不检查这个条件。<br>动态类型的来源无从核对的字段，它自己作为传入值、或继续往下取子字段时，仍按动态类型照报 S8、S11、S16。引用这种动态类型列表（来源无从核对，或已按 S16 报告）且合乎 S9 的引用字段，同样以它为终点不查 S12，作为传入值或继续往下取子字段时仍按动态类型照报 S8、S11、S16 |
| S20 | 重名的后一个成员（参数排在字段前面）。标识符重复、名称重复各报一条；三个重名报两条。<br>两个字段（或两个参数）标识符相同时：后一个只报 S20，其余规则都不再检查它，名字一律指第一个；它写到的 `{$参数}` 照样算作用到（S15）。<br>字段与参数标识符相同时：报在字段上；`{x}` 和 `{$x}` 写法不同，两者照常检查 |
| V3 | 类型名无法解析或所写版本不是定稿时刻的最新定稿版本（不存在；不带版本却不是本设计的草稿；带版本却不在类型库中，或低于该类型当前的最新定稿版本；本设计里有草稿的类型却写了带版本的全名）：报在用到它的字段或参数；校验表达式中的类型字面量违反本条时，按句法树中出现的每一处报在这条校验（传参中写类型字面量一律按 S8 报告） |
| S3 | 在类型的依赖关系图（节点是类型，不看版本号；内置类型没有出边；本设计有草稿的类型取草稿中的字段类型、参数类型、表达式里的每一处类型字面量，其他已定稿类型取 `finalized` 中该类型最新定稿版本中 V2 记下的引用；`check.design` 带 `finalized` 时同样适用）上，经过本设计草稿的环（包括自环）中，草稿上落在环上的每一处出边各报一条：边是字段的类型或参数的类型指向本设计中的草稿（包括本类型自己）或其他已定稿类型，报在这个字段或参数上；边是校验表达式中的类型字面量指向本设计中的草稿（包括本类型自己）或其他已定稿类型，报在这条校验（`#类型校验n` 或 `#字段/字段校验n`）上；同一条校验里多处类型字面量落在环上时，各报一条。已定稿类型内部的边不报；不在环上的边不报；经过动态类型的嵌套不算边 |
| S10 | 按引用传递的参数（直接用作引用目标，或经转交成为引用目标；已定稿类型的参数也算）接收了集合：报在这个传参。传入单个值（字面量、非列表的字段或参数）的，数量不对，只按 S7 报告 |
| V6 | 每份草稿的整棵依赖树（字段类型、参数类型、表达式中的类型字面量，沿草稿和已定稿版本一直往下）里，同一个类型出现了不止一个版本（本设计的草稿也算一个版本）：报在这份草稿上（类型本身，不写成员），每个冲突的类型名报一条。草稿中违反 V3（无法解析，或写了非最新版本）的类型名不进入 V6 的依赖树；已定稿版本中 V2 记下的版本号（含处于落后状态的旧版本）照常按记下的版本进入依赖树 |

另外两条约定：
- 传参的值不合句法，按 S8 报告；表达式不合句法，按 S12 报告（v9.7）。
- S17、S18 由交换格式保证：设计包中的类型条目是 `def/core/` 下或不在 `def/` 下的名字、类型位置没写带根的全名（如 `person`）、写了内置校验，读入时就被拒绝（`FORMAT_VALUE_INVALID`），不进入静态检查。同一个包里全名重复，也在读入时拒绝。
- S15 看名字按句法找：表达式、传参的值里，文本字面量引号中的 `{$x}` 不算用到；自然语言校验里写到的 `{$x}` 算；表达式、传参的值不合句法时，按其中写到的 `{名字}` 算。

### 5. 存储（计划 2.2）

| 能力 | 输入 | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `db.roundtrip` | 包往返：`{"sample": 文件名}`、`{"package": 一个包}` 或 `{"text": 包原文}`（设计包可另加 `"finalized": [已定稿版本…]` 作为库中已有的定稿依赖）；<br>已定稿版本往返：`{"finalized": [已定稿版本…]}` | `{"text_of": "input"}`（从数据库还原并按规范写法写出的文本，与输入逐字相同） | `FORMAT_*`（同 `model.roundtrip`）、`REFERENCE_UNRESOLVED`、`STORAGE_CONFLICT` |
| `db.lookup` | `{"name": 类型名, "design"?: 设计名称, "designs"?: [设计包…], "finalized"?: [已定稿版本…]}` | 内置：`{"status": "内置", "name": 名称}`；<br>草稿：`{"status": "草稿", "design": 设计名称, "name": 名称}`；<br>已定稿：`{"status": "已定稿", "version": 版本号, "name": 名称, "deprecated": 布尔}` | `TYPE_INVALID`、`TYPE_NOT_FOUND` |

**已定稿版本条目**（在 `check.design` 的 `finalized` 之上扩充，`TC-DB` 与 `TC-V-DRAFT`、`TC-V-FINAL`、`TC-V-CASCADE` 共用）：在交换格式第四节类型条目的 `identifier` 之后、其余键（`name`、`description`、`params`、`sentence`、`fields`、`type_checks`）之前，依次写版本属性：

| 键 | 内容 |
|---|---|
| `version` | 正整数，必填 |
| `upgrade_reason` | `"自身修改"` 或 `"级联"`。只在 `check.design`、`db.lookup`、`db.roundtrip` 包往返附带的依赖 `finalized` 以及第 6 小节的状态 `state.finalized` 输入中可以省略（默认 `"自身修改"`）；`db.roundtrip` 的已定稿版本往返输入以及所有写出结果中必须写明 |
| `causes` | `["def/…@版本", …]`，引起本次升级的下层版本全名列表（按类型全名字典序排列）。每个元素是带版本的静态类型名，每个下层类型最多一条，不能指向本版本自身，否则报 `FORMAT_VALUE_INVALID`；`upgrade_reason` 为 `"级联"` 时必填，为 `"自身修改"` 时不写 |
| `deprecated` | 标为不再推荐时写 `true`；未标时不写（写出 `db.lookup` 的结果时恒写布尔值） |

说明：

- **预置数据**：除测试内置包本身的往返（`package` 为 `"内置"`）时从空库开始外，其余用例都先把 `docs/design/types/builtin.json` 存入数据库，再按顺序存入 `finalized` 和设计包。
- **往返比较**：`db.roundtrip` 必须真正经过库表存入并按外键还原（类型引用从外键还原为全名或 `全名@版本`，引用目标从字段/参数外键还原为 `标识符` 或 `$标识符`，版本原因从原因表按顺序还原）。包往返要求还原出的 JSON 文本与输入原文逐字一致；只有 `finalized` 的往返，输入必须写全 `upgrade_reason`，按顺序还原全部已定稿版本条目并按规范写法序列化，与输入 `finalized` 的规范文本逐字一致。
- **查找与可见性**：内置类型不带版本，在任何位置都能查到；已定稿版本必须写 `def/…@版本`，在任何设计内或设计外都能查到，标为不再推荐（`deprecated: true`）的版本照样查得到；草稿写不带版本的静态类型全名，**只在本设计内可见**——只有传入 `"design"` 且该进行中的设计内有这份草稿时才能查到，未传 `"design"`、传入别的设计名、或只有已定稿版本却没写 `@版本`，都返回 `TYPE_NOT_FOUND`。只有 `type_def`、没有任何版本或草稿行的全名（如仅因不带版本的引用而自动登记，或删除草稿、放弃设计后留下），不算已存在的类型，`db.lookup` 一律返回 `TYPE_NOT_FOUND`。
- **错误码与检查先后**：与第 6 小节统一按“格式（`FORMAT_*`，含第 4 步 `identifier` 的 `TYPE_BUILTIN`）→ 设计与草稿状态（`DESIGN_*`、`DRAFT_*`、`TYPE_NOT_FOUND`、`TYPE_ALREADY_EXISTS`；`db.roundtrip` 无此步）→ 引用（`REFERENCE_UNRESOLVED`）→ 库表约束（`STORAGE_CONFLICT`）”的顺序检查，每一步对整个输入查完再进入下一步。`db.roundtrip` 的顶层输入同样按格式检查：顶层不是非空对象、`sample`/`package`/`text` 同时给出多于一个、`finalized` 不是非空数组或随内置包出现报 `FORMAT_STRUCTURE_INVALID`，含未知顶层键报 `FORMAT_KEY_UNKNOWN`。`REFERENCE_UNRESOLVED` 指库表外键存不下的引用：带版本的已定稿版本不存在、内置类型不存在、`ref_target` 在本类型内不存在（本类型没有这个参数或字段；目标字段在本类型内存在但排在后面、或指向本字段自己时照样存入并原样还原，由定稿时的 S9 检查）、表达式或传参句法树中的类型字面量（带版本的或内置的）不存在、`causes` 中的原因版本不存在，或 `finalized`（已定稿版本）中出现不带版本的静态类型引用；不带版本的静态类型一律放行（库中还没有 `type_def` 就登记一个，照样存入并原样还原，它是不是本设计的草稿只在定稿时由 V3 检查）**只适用于设计包中的草稿**。`STORAGE_CONFLICT` 指违反 `type-library.sql` 的唯一键、CHECK 约束，或写入的文字超过各 `VARCHAR(N)` 列的字符宽度：列表字段的 `list_spec` 不满足 `max_items >= min_items` 且 `max_items >= 1`（`chk_type_field_quantity`）；同一类型内参数的标识符或名称重复（`uk_type_param_identifier`、`uk_type_param_name`）；同一类型内字段的标识符或名称重复（`uk_type_field_identifier`、`uk_type_field_name`；参数与字段分属两张表，标识符相同照样存入，定稿时由 S20 检查）；同一字段重复传同一参数（`uk_type_field_arg_param`）；`finalized` 中同一 `(identifier, version)` 重复（`uk_type_version_no`）；以及设计、类型、参数、字段、传参、校验、类型字面量写入库表时文字超过对应列的字符宽度（包括 `type_field.type_path` 存放动态类型 `{…}` 去掉花括号后的路径超过 255，以及 `type_literal_ref.literal_text` 存放 `全名@版本号` 超过 255；检查先后不变，与其他库表约束同在最后一步。含四字节字符如表情符号时，H2 可能比 MySQL 先判超长，以 MySQL 和参考实现为准，用例只使用基本平面字符；`db.lookup` 预置数据超长时，与其他约束冲突一样报“输入本身不合法”）。`TYPE_INVALID` 指 `name` 不是合法的内置或静态类型名（含 `def/core/…@版本`、动态类型 `{…}` 或 `dyn/…`）。

### 6. 版本与导入导出（计划 2.3–2.5、2.7）

本小节的用例按实现步骤分为四组，一个用例组只属于一步：计划 2.3 对应 `TC-V-DRAFT`（设计与草稿），2.4 对应 `TC-V-FINAL`（定稿与版本保留），2.5 对应 `TC-V-CASCADE`（级联升级与预演），2.7 对应 `TC-V-IO`（导入与导出）。

每个用例是“给定类型库的状态 `state` + 做一个操作 → 期望结果”，一个用例只测一件事。内置类型（`builtin.json`）总是预置在类型库中。

**状态的写法**（`input` 中的 `"state"`，为空库时可省略）：

| 键 | 内容 |
|---|---|
| `finalized` | `[已定稿版本条目…]`，写法同第 5 小节，按依赖顺序排列 |
| `designs` | `[设计…]`。每个设计包含：`name`（设计名称，必填，同一状态内不重名）、`description`（设计说明，可选）、`status`（`"进行中"`、`"已定稿"` 或 `"已放弃"`，可选，默认 `"进行中"`）、`types`（`[草稿的类型条目…]`，可选，仅 `"进行中"` 的设计可含草稿）、`cascade_causes`（`{类型全名: ["def/…@版本", …]}`，可选，仅用于预置此前级联检查不通过所生成的草稿在创建时记下的原因版本） |

**能力与操作**：

| 能力 | 输入（除可选的 `"state"` 外） | `ok` 的结果 | 错误码 |
|---|---|---|---|
| `library.create_design`（新建设计） | `{"name": 设计名称, "description"?: 说明}` | `{"design": {"name": …, "description"?: …, "status": "进行中"}}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`DESIGN_NAME_RESERVED`、`DESIGN_NAME_EXISTS`、`STORAGE_CONFLICT` |
| `library.abandon_design`（放弃设计） | `{"design": 设计名称}` | `{"design": 设计名称, "status": "已放弃", "deleted_drafts": [类型全名…]}`（按字典序） | `DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN` |
| `library.create_draft`（新建草稿） | 已有类型：`{"design": 设计名称, "identifier": 类型全名}`；<br>新类型：`{"design": 设计名称, "entry": 类型条目}` | `{"design": 设计名称, "entry": 草稿条目}`（已有类型取最新定稿版本为底稿） | `FORMAT_*`、`TYPE_INVALID`、`TYPE_BUILTIN`、`DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN`、`DRAFT_ALREADY_EXISTS`、`TYPE_NOT_FOUND`、`TYPE_ALREADY_EXISTS`、`REFERENCE_UNRESOLVED`、`STORAGE_CONFLICT` |
| `library.save_draft`（保存草稿） | `{"design": 设计名称, "entry": 类型条目}` | `{"design": 设计名称, "entry": 草稿条目}` | `FORMAT_*`、`TYPE_BUILTIN`、`DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN`、`DRAFT_NOT_FOUND`、`REFERENCE_UNRESOLVED`、`STORAGE_CONFLICT` |
| `library.delete_draft`（删除草稿） | `{"design": 设计名称, "identifier": 类型全名}` | `{"design": 设计名称, "deleted": 类型全名}` | `TYPE_INVALID`、`TYPE_BUILTIN`、`DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN`、`DRAFT_NOT_FOUND` |
| `library.finalize`（定稿） | `{"design": 设计名称}` | 见下 | `DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN`、`DESIGN_EMPTY`、`STORAGE_CONFLICT` |
| `library.preview`（预演） | `{"design": 设计名称}` | 与 `library.finalize` 完全相同（但不修改库状态） | `DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN`、`DESIGN_EMPTY`、`STORAGE_CONFLICT` |
| `library.deprecate`（标为不再推荐） | `{"name": "def/…@版本"}` | `{"name": "def/…@版本", "deprecated": true}` | `TYPE_INVALID`、`TYPE_BUILTIN`、`NOT_FINALIZED`、`VERSION_NOT_FOUND` |
| `library.delete_version`（删除版本） | `{"name": "def/…@版本"}` | —（已定稿版本一律不可删，V9） | `TYPE_INVALID`、`TYPE_BUILTIN`、`NOT_FINALIZED`、`VERSION_NOT_FOUND`、`VERSION_CANNOT_DELETE` |
| `library.export`（导出设计包） | `{"design": 设计名称}` | `{"package": 规范设计包, "references": [外部类型最新定稿版本…]}` | `DESIGN_NOT_FOUND`、`DESIGN_NOT_OPEN`、`DESIGN_EMPTY` |
| `library.import_preview`（导入预览） | `{"package": 设计包}` 或 `{"text": 包原文}` | 见下（不修改库状态） | `FORMAT_*`、`DESIGN_NAME_RESERVED`、`DESIGN_NOT_OPEN`、`DRAFT_ALREADY_EXISTS`、`REFERENCE_UNRESOLVED`、`STORAGE_CONFLICT` |
| `library.import`（导入确认） | `{"package": 设计包, "preview": 预览结果}` 或 `{"text": 包原文, "preview": 预览结果}` | 与通过态 `library.import_preview` 相同（并提交落库） | `FORMAT_*`、`DESIGN_NAME_RESERVED`、`DESIGN_NOT_OPEN`、`DRAFT_ALREADY_EXISTS`、`REFERENCE_UNRESOLVED`、`STORAGE_CONFLICT`、`IMPORT_PREVIEW_STALE` |

**定稿与预演的 `ok` 结果**：

- **本设计静态检查（含 V3、V6）不通过**：整个设计不定稿，不触发级联，返回 `{"finalized": false, "errors": [{"rule": …, "at": …}, …]}`（报错清单格式与排序同 `check.design`）。
- **本设计静态检查通过**：返回
  - `"finalized": true`；
  - `"versions": [新定稿版本条目…]`：只按本设计草稿之间不带版本的引用排自下而上的依赖顺序，同一批依赖已就绪的草稿之间按 `identifier` 字典序排列，不看经外部已定稿类型的间接依赖。每个元素按第 5 小节“已定稿版本条目”写出完整内容：版本号为该类型此前最新版本号加 1（首次为 1）；设计内不带版本的引用（字段类型、参数类型、校验表达式句法树中的类型字面量，不含文本字面量引号内和自然语言校验中的文字）全部锁定为本次刚定稿的 `@版本`（V2）；普通草稿 `upgrade_reason` 为 `"自身修改"`（不沿用上一版本的 `deprecated` 标记），级联生成的草稿 `upgrade_reason` 为 `"级联"`、带创建草稿时记下的 `"causes"`，并沿用底稿的 `deprecated` 标记；
  - `"cascade": [上层处理结果…]`：对直接或间接用到本次定稿类型的已定稿类型（在定稿后的类型依赖关系图上按各自最新定稿版本中 V2 记下的下层类型判断，不按版本号回追下层的历史版本；包括本设计刚定稿的类型），按自下而上依赖顺序（同批就绪的按 `identifier` 字典序）逐个按“3.1 已有草稿 → 3.2 等待 → 3.3 本设计刚定稿且没有过时引用（不处理、不列入 `cascade`）→ 3.4 出新版本”的顺序判断，每个类型最多出现一次；没有需要列入的上层时为空数组 `[]`。每项按规范第七部分的分支写出：
    - 自动升版通过（3.4）：`{"identifier": 类型全名, "result": "已升级", "version": 新版本号, "upgrade_reason": "级联", "causes": ["def/…@版本", …], "deprecated"?: true, "entry": 替换版本号后的类型条目}`（`causes` 非空，按类型全名字典序记本次所有发生替换的下层新版本，每个下层类型一条；底稿已标为不再推荐时沿用并写 `"deprecated": true`，未标时不写）；
    - 自动升版检查不通过（3.4）：`{"identifier": 类型全名, "result": "检查不通过", "causes": ["def/…@版本", …], "errors": [报错…], "entry": 替换版本号后的草稿条目}`（`causes` 非空）；
    - 已有草稿（3.1）：`{"identifier": 类型全名, "result": "已有草稿"}`；
    - 等待下层（3.2）：`{"identifier": 类型全名, "result": "等待"}`；
  - `"cascade_design": "级联：<触发的设计名称>"`：仅当 `cascade` 中至少有一项为 `"检查不通过"`（即实际新建了级联设计）时写出；没有草稿要放时不建级联设计，也不写该键。级联设计名由系统拼出，触发设计名超过 125 个字符时，一旦有级联检查不通过，`"级联：<触发的设计名称>"` 超过 `type_design.name` 的 128 字符上限，定稿（及预演）会报 `STORAGE_CONFLICT` 并整体回滚；嵌套的级联设计每层再多 3 个字符。同样，定稿 V2 锁定补上 `@版本` 或级联 3.4 替换版本号后若令校验原文（2000）或类型字面量（255）超过列宽，也报 `STORAGE_CONFLICT` 并整体回滚。

**导入与导出的 `ok` 结果与检查先后**（详见 `docs/design/import-export.md`）：

- **导出（`library.export`）**：目标须是进行中、至少含一份草稿的设计（含进行中的级联设计）。`package` 按交换格式第八节规范写法输出，`types` 按设计内草稿顺序（`package_seq`）排列，`language_version` 一律写当前版本（`"9.15"`）。`references` 扫描本设计全部草稿在 V2 范围（字段类型、参数类型、表达式校验中的类型字面量）直接引用的静态类型：凡本设计中没有它的草稿、且在类型库中已有定稿版本的，不论草稿写没写版本号、写的是旧版本还是最新版本，每个类型只列一条，一律取该类型的最新定稿版本，按 `identifier` 升序排列；每条结构为 `identifier`、`version` 加定义正文，不含 `upgrade_reason`、`causes`、`deprecated` 等审计字段；被引用的外部类型从未定稿时不列出。
- **导入目标与替换语义**：由包内 `design.name` 决定——无同名设计则新建设计（名称以 `"级联："` 开头报 `DESIGN_NAME_RESERVED`）；有同名进行中设计（含级联设计）则原子替换其说明与草稿（删去缺席草稿及其级联原因；按规范写法比较更新或保留已有草稿并保留其原顺序与原级联原因；按包内顺序在保留草稿后追加新类型或基于最新定稿版本的类型草稿）；同名设计已定稿或已放弃报 `DESIGN_NOT_OPEN`；包内类型在其他进行中设计里已有草稿报 `DRAFT_ALREADY_EXISTS`。
- **导入检查顺序与结果**：按“1. 请求外层格式（`FORMAT_*`：`import` 的 `preview` 只要求存在且是 JSON 对象，不单独规定或检查其内部结构与取值）→ 2. 包格式（`FORMAT_*`，导入 `"内置"` 包报 `FORMAT_UNSUPPORTED`）→ 3. 设计状态与跨设计草稿唯一性（`DESIGN_NAME_RESERVED`、`DESIGN_NOT_OPEN`、`DRAFT_ALREADY_EXISTS`）→ 4. 整包外键引用（`REFERENCE_UNRESOLVED`）与库表约束（`STORAGE_CONFLICT`）→ 5. 套用后定稿级静态检查（全部 S 组规则、V3、V6）”执行。前 4 步每层查完整个输入再进入下一层，只报第一处错误码；第 5 步在事务内套用后：
  - 若静态检查有报错：回滚事务。`import_preview` 返回 `ok`：`{"valid": false, "errors": [{"rule": …, "at": …}, …]}`；`import` 回滚并报 `IMPORT_PREVIEW_STALE`。
  - 若静态检查无报错：生成通过态预览摘要 `actual` = `{"valid": true, "design": 设计名, "design_action": "新建"|"替换", "description"?: 说明, "description_action": "不变"|"新增"|"更新"|"清除", "types": [...]}`（`types` 依次为保留草稿按原序 `"不变"`/`"修改"` → 新加入类型按包序 `"新增"` 或 `"基于已定稿"` 附 `"base_version"` → 删除草稿按原序 `"删除"`）。`import_preview` 无条件回滚并返回 `{"ok": actual}`；`import` 当且仅当 `actual.valid === true` 且 `actual` 与请求传入的 `preview` 按 JSON 严格相等时提交事务并返回 `{"ok": actual}`，其余情况一律回滚并报 `IMPORT_PREVIEW_STALE`。

**错误码与草稿引用边界**：

- 操作本身不允许的返回错误码：`DESIGN_NAME_RESERVED`（新建设计的名称以 `"级联："` 开头）、`DESIGN_NAME_EXISTS`（新建设计与库中进行中、已定稿或已放弃的设计重名）、`DESIGN_NOT_OPEN`（对已定稿或已放弃的设计增删改草稿、放弃或再次定稿）、`DESIGN_EMPTY`（设计内没有草稿时定稿或预演）、`DRAFT_ALREADY_EXISTS`（同一类型在本设计或别的设计已有草稿，V1）、`DRAFT_NOT_FOUND`（保存或删除不存在的草稿，含未建草稿直接改已定稿类型，V1）、`TYPE_ALREADY_EXISTS`（已有定稿版本的类型新建草稿时未以最新定稿版本为底稿而直接传 `entry`）、`TYPE_BUILTIN`（对 `def/core/…` 建草稿、保存草稿、删除草稿、标为不再推荐或删版本，V10）、`NOT_FINALIZED`（对不带版本号的静态类型名调标为不再推荐或删除版本）、`VERSION_CANNOT_DELETE`（删除已存在的定稿版本，V9）。`library.create_draft` 以“有没有已定稿版本”区分已有类型（传 `identifier`）和新类型（传 `entry`）；只有 `type_def`、没有任何版本或草稿行的全名不算已存在的类型，新类型建草稿时若已登记了 `type_def` 就直接复用。`create_draft`（`identifier` 分支）与 `delete_draft` 传入带版本号的静态类型名（如 `"def/a/item@1"`）、动态类型或不合法写法时报 `TYPE_INVALID`；`create_draft`（`entry` 分支）与 `save_draft` 的 `entry` 先过四步格式检查的第 1–3 步（结构与键），在第 4 步检查 `entry.identifier` 取值时若为 `def/core/…` 报 `TYPE_BUILTIN`，其余取值错误报 `FORMAT_VALUE_INVALID`。
- 草稿保存时的引用与库表约束检查：同一条规则只在一处检查。新建、保存草稿按“格式（`FORMAT_*`，含第 4 步 `identifier` 的 `TYPE_BUILTIN`）→ 设计与草稿状态（`DESIGN_*`、`DRAFT_*`、`TYPE_NOT_FOUND`、`TYPE_ALREADY_EXISTS`）→ 引用（`REFERENCE_UNRESOLVED`）→ 库表约束（`STORAGE_CONFLICT`）”的先后顺序检查，每一步对整个输入查完再进入下一步。`REFERENCE_UNRESOLVED` 只拒绝库表外键存不下的引用：带版本的已定稿版本不存在、内置类型不存在、`ref_target` 在本类型内不存在（本类型没有这个参数或字段；目标字段存在但排在后面、或指向自己照样保存，由定稿时的 S9 检查）、表达式或传参句法树中的类型字面量（带版本的或内置的）不存在（带版本引用是不是该类型的最新定稿版本，在保存草稿时不检查，留到定稿时由 V3 检查）；不带版本的静态类型一律放行（还没有 `type_def` 就登记一个），它是不是本设计的草稿只在定稿时由 V3 检查。`STORAGE_CONFLICT` 与第 5 小节一致，对应 `type-library.sql` 的表级约束与文字列宽度上限：列表字段的 `list_spec` 不满足 `max_items >= min_items` 且 `max_items >= 1`（`chk_type_field_quantity`）、同一类型内参数的标识符或名称重复（`uk_type_param_identifier`、`uk_type_param_name`）、同一类型内字段的标识符或名称重复（`uk_type_field_identifier`、`uk_type_field_name`）、同一字段重复传同一参数（`uk_type_field_arg_param`），以及设计、类型条目或类型字面量的文字超过对应列的字符宽度。

**前置状态核对与比较规则**：

- 用例给的前置状态 `state` 本身不合规时（同一类型两份草稿、设计重名、已定稿或已放弃的设计含草稿、不是 `"级联："` 开头的设计带 `cascade_causes`、`cascade_causes` 指向不存在的版本或不是该设计的草稿、`state.finalized` 中已定稿类型之间成环或出现不带版本的静态类型引用或版本号不从 1 连续递增、条目违反上述库表约束），参考实现直接报“用例写法错误”，不作为期望结果；`casecheck.py` 照此核对。
- `ok` 的结果按第二节规则做 JSON 精确比较（键、取值、数组顺序都一致）。
- 测试代码（含 `casecheck.py --reference` 和实现阶段的测试运行器）同时核对执行后从类型库读出的状态：由执行前的状态和返回结果机械构造完整的期望后状态（全部已定稿版本、全部设计及其草稿和 `cascade_causes`），直接与执行后的状态整体比较；导出、导入预览、预演、报错、`"finalized": false` 的用例，执行前后状态完全相同。
- 比较状态时，两边的 `finalized` 都先按（类型全名，版本号）排序（定稿是把草稿原地改为定稿，新版本在库里的先后与追加到期望状态末尾的先后不同）；`designs` 按设计创建先后，设计内草稿按设计内顺序（保存草稿保持原位置，删除草稿留下的空缺不重排，新建草稿排在最后），`cascade_causes` 的值按原因记下的先后（预置时按下层类型全名字典序）。已放弃、已定稿的设计不应留有任何草稿。

### 7. 链接与执行计划（计划 3.1–3.3）

本小节的用例按实现步骤分为三组，一个用例组只属于一步，全部能力归属验证台第 5 层“链接”（`link`）：

| 计划步骤 | 用例组文件 | `group` 名称 | `title` | 该组包含的全部 `capability` |
|---|---|---|---|---|
| `3.1` 执行记录与全局标识生成器 | `server/src/test/resources/lang/TC-LINK-EXEC.json` | `TC-LINK-EXEC` | `执行记录与全局标识` | `link.allocate_id`、`link.create_execution`、`link.get_execution`、`link.void_execution` |
| `3.2` 链接解析、`L1`、`L2` 与链接问题 | `server/src/test/resources/lang/TC-LINK.json` | `TC-LINK` | `链接解析与校验` | `link.check` |
| `3.3` 执行计划生成与随执行保存 | `server/src/test/resources/lang/TC-PLAN.json` | `TC-PLAN` | `执行计划与快照保存` | `link.prepare_execution`、`link.get_plan` |

#### （一）阶段 3 运行表列设计与全局标识生成器（对应 `docs/design/db-schema.md` 原则 `R1`、`R5`、`R7`）

沿用 `docs/design/db/type-library.sql` 的统一约定：表名以 `run_` 开头，`BIGINT` 自增主键 `id`，每列写 `COMMENT`，约束以 `uk_`、`fk_`、`chk_` 命名，外键不设 `ON DELETE` / `ON UPDATE` 级联动作，且 `CHECK` 约束不引用 `AUTO_INCREMENT` 主键列。

1. **步骤 `3.1` 建表：`run_ident`（全局标识分配账本）与 `run_execution`（单环节执行记录）**

```sql
CREATE TABLE run_ident (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    seq BIGINT NOT NULL COMMENT '全局单调递增分配序号，从1开始',
    ident VARCHAR(32) NOT NULL COMMENT '全局唯一标识（小写字母开头、只含小写字母和数字，一、1；G3 永不删除、不复用）',
    allocated_for VARCHAR(16) NOT NULL COMMENT '分配用途: EXECUTION 执行(根实例) | INSTANCE 下层实例或列表项(4.2) | GENERAL 独立分配',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '分配时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_ident_seq UNIQUE (seq),
    CONSTRAINT uk_run_ident_ident UNIQUE (ident),
    CONSTRAINT chk_run_ident_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_ident_for CHECK (allocated_for IN ('EXECUTION', 'INSTANCE', 'GENERAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='全局标识分配账本(R1、G3)：只增不删，跨执行与实例全局唯一不复用';

CREATE TABLE run_execution (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    ident VARCHAR(32) NOT NULL COMMENT '执行标识，直接用作根实例标识(一、3，五、2，R1)',
    stage_ident VARCHAR(64) NOT NULL COMMENT '环节标识，符合一、1标识符规则(五、2)',
    entry_version_id BIGINT NOT NULL COMMENT '入口类型已定稿版本(type_version.id，须为 FINAL；无 ON DELETE 保护 V9)',
    status VARCHAR(16) NOT NULL COMMENT '运行状态: CREATED 已创建 | PLANNED 已就绪 | RUNNING 执行中 | ENDED 已结束',
    outcome VARCHAR(16) NULL COMMENT '执行结局(五、16): COMPLETED 完成 | INCOMPLETE 未完成 | VOIDED 已作废；仅 ENDED 非空',
    upstream_execution_id BIGINT NULL COMMENT '绑定的上游环节执行(run_execution.id)；单环节为空，8.1多环节启用',
    superseded_by_id BIGINT NULL COMMENT '被哪次新执行取代(run_execution.id)；仅 outcome=VOIDED 时可填',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    ended_at DATETIME NULL COMMENT '结束时间，仅 ENDED 非空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_execution_ident UNIQUE (ident),
    CONSTRAINT fk_run_execution_ident FOREIGN KEY (ident) REFERENCES run_ident (ident),
    CONSTRAINT fk_run_execution_entry_version FOREIGN KEY (entry_version_id) REFERENCES type_version (id),
    CONSTRAINT fk_run_execution_upstream FOREIGN KEY (upstream_execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_execution_superseded_by FOREIGN KEY (superseded_by_id) REFERENCES run_execution (id),
    CONSTRAINT chk_run_execution_status CHECK (
        (status IN ('CREATED', 'PLANNED', 'RUNNING') AND outcome IS NULL AND ended_at IS NULL AND superseded_by_id IS NULL)
        OR (status = 'ENDED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED', 'INCOMPLETE') AND ended_at IS NOT NULL AND superseded_by_id IS NULL)
        OR (status = 'ENDED' AND outcome IS NOT NULL AND outcome = 'VOIDED' AND ended_at IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一次单环节执行记录(五、2，五、16，R1，R7)';
```

- **数据库保证与程序保证分工**：
  - 数据库保证：`ident` 全局唯一且必先登记于 `run_ident`（`uk_run_ident_ident`、`fk_run_execution_ident`）；被执行引用过的 `type_version` 物理上不可删除（`fk_run_execution_entry_version`，落实 `V9`）；`status`、`outcome`、`ended_at`、`superseded_by_id` 状态组合合法（`chk_run_execution_status`）；`stage_ident` 列宽上限 `64` 字符。
  - 程序保证：`ident` 词法满足 `^[a-z][a-z0-9]*$`；`stage_ident` 词法满足 `^[a-z][a-z0-9_]*$`；`entry_version_id` 指向的 `type_version.status = 'FINAL'`；`upstream_execution_id <> id` 且 `superseded_by_id <> id`；`run_ident` 与 `run_execution` 只增不删（作废仅更新 `status='ENDED', outcome='VOIDED', ended_at, superseded_by_id`）。
- **状态与结局取值码和 JSON 中文取值映射**：
  - `status`：`CREATED` ↔ `"已创建"`（`3.1` 仅建执行记录尚未生成计划）、`PLANNED` ↔ `"已就绪"`（`3.3` 已通过链接并保存执行计划快照）、`RUNNING` ↔ `"执行中"`（阶段 5 填写中）、`ENDED` ↔ `"已结束"`；
  - `outcome`：`COMPLETED` ↔ `"完成"`、`INCOMPLETE` ↔ `"未完成"`、`VOIDED` ↔ `"已作废"`（非 `ENDED` 时数据库为 `NULL`，JSON 中省略 `outcome` 键）。

2. **步骤 `3.3` 建表：`run_plan`（执行计划快照表）**

```sql
CREATE TABLE run_plan (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)，一对一关联',
    format_version VARCHAR(32) NOT NULL COMMENT '计划快照格式版本，当前固定为 baton-plan/1',
    plan_json LONGTEXT NOT NULL COMMENT '执行计划完整JSON快照(五、3，R5，V9；写入后永不修改)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_plan_execution UNIQUE (execution_id),
    CONSTRAINT fk_run_plan_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT chk_run_plan_format CHECK (format_version = 'baton-plan/1')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行计划快照(五、3，R5，V9)：与执行一对一，随执行永久保留';
```

- 与 `run_execution` 通过 `uk_run_plan_execution` + `fk_run_plan_execution` 严格一对一绑定；无 `updated_at` 列，计划写入后在整次执行及后续类型库升版、标为不再推荐或执行作废后永久原样保留（`R5`、`V9`）。

3. **全局标识生成器的确定性编码规则（`一、1`、`G3`）**
- **格式规则**：符合规范 `一、1` 实例标识规则——以小写字母开头，只用半角小写字母 `a`–`z` 和数字 `0`–`9`（正则 `^[a-z][a-z0-9]*$`），长度不超过 `32`。
- **确定性编码**：在同一写事务内取 `next_seq = COALESCE(MAX(seq), 0) + 1`（从 `1` 起递增），格式化候选标识为 `f"r{next_seq:02d}"`（`seq = 1 → "r01"`，…，`9 → "r09"`，`10 → "r10"`，…，`100 → "r100"`；`01`–`09` 为 3 字符带前导 `0`，`>= 10` 首数字非 `0`，双射无碰撞）。前置 `state` 预置了任意合法历史标识时按顺序写入 `run_ident`；新分配时若候选 `f"r{next_seq:02d}"` 已存在于 `run_ident`，则持续递增 `next_seq` 直至找到未占用的 `ident` 并写入 `run_ident`。事务因 `STORAGE_CONFLICT` 回滚或链接未开始时，`run_ident` 不落表、不消耗标识；一旦提交（即使后续执行作废），`run_ident` 行永不删除、绝不复用（`G3`）。

#### （二）前置状态 `state` 结构与联合合规规则

内置类型（`builtin.json`）总是预置在类型库中。`state` 省略时视为空库与空运行态；给出时必须是 JSON 对象，违反下列任一约束均按“用例写法错误”（`CaseStateError` / `StateRejectedException`）拒绝，不作为被测能力错误码：

| 键 | 内容与联合合规约束 |
|---|---|
| `finalized` | `[已定稿版本条目…]`，可选数组（允许 `[]`）。条目格式与列宽约束同第 5、6 小节；并且**额外核对单类型静态语义规则 `S1`、`S5`–`S12`（含 `S10`）、`S15`、`S16`、`S19`、`S20`**（按条目自身已锁定的 `@版本` 在 `U = finalized ∪ corrupted_finalized` 并集中解析依赖，**不启用**草稿级 `V3`“必须引用最新版本/同设计草稿不带版本”与整树 `V6`，以保留落后版本和 `L2` 冲突树在 `state.finalized` 中的合法性；存在任何 `S*` 或无法解析类型的报错均判前置状态非法） |
| `corrupted_finalized` | `[模拟版本损坏的已定稿版本条目…]`，可选数组（允许 `[]`），**仅允许在 `capability in {"link.check", "link.prepare_execution"}` 时出现该键**（其余 5 个能力只要 `state` 出现 `"corrupted_finalized"` 键，无论是否为空数组，一律报前置状态非法）。为在真实数据库（外键与 `CHECK` 全开）中无损存入并原样读回，精确允许且要求**至少包含 1 处**以下两类 `L1` 损坏之一：① `params[*].type` 或 `fields[*].type` 写不带版本号的静态类型名 `def/…`（库表存为 `type_ref_kind='DRAFT'` 指向自动补登的 `type_def`，模拟定稿版本锁定损坏或指向草稿；若写内置类型或带版本静态类型，则须分别存在于 `builtin.json` 或 `U` 并集中以满足外键）；② 表达式校验 `content` 句法树中含不存在的带版本静态类型 `def/…@N`、不带版本的静态类型 `def/…` 或不存在的内置类型 `def/core/…`（预置落库时不可解析字面量跳过 `type_literal_ref` 行，原文保存在 `content` 列中）。**同时除上述 `V3`/`L1` 类型名损坏外，单类型 `S` 组规则（`S1`、`S5`–`S12` 含 `S10`、`S15`、`S16`、`S19`、`S20`）报错数须为 `0`，严禁混入无 `L1` 损坏或违反 `S*` 规则的条目** |
| **`U = finalized ∪ corrupted_finalized` 并集联合不变量与拓扑落库** | 将 `finalized` 与 `corrupted_finalized` 合并为并集 `U` 联合校验：① `(identifier, version)` 在 `U` 上全局唯一不重号；② 对 `U` 中出现的每个 `identifier`，其版本号集合必须是从 `1` 开始连续递增的 `{1, 2, …, m}`（无跳号；同一列表内同类型版本须升序）；③ `upgrade_reason == "级联"` 时 `causes` 中的每个 `B@w` 须存在于 `U` 且下层类型不重复、不指自身；④ 在版本级外键依赖有向图 `fk_deps[(A, v)]`（汇集 `params`、`fields`、表达式与传参字面量及 `causes` 中指向 `U` 内已定稿版本的全部边）上执行自下而上拓扑排序 `_topo_sort(U_keys, fk_deps)`，有环即拒绝，无环则按此版本级拓扑序依次落入 `type_version`（均存为 `status = 'FINAL'`），完整支持 `leaf@1 [正常] <- corrupt_mid@1 [损坏] <- root@1 [正常]` 等任意跨列表多层夹心引用；⑤ 在 `U` 中各类型最新定稿版本构成的类型级依赖图（只看 `identifier` 不看版本号）上同样核对无环 |
| `designs` | `[设计…]`，可选数组（允许 `[]`），格式与约束同第 6 小节，在 `U` 落库后对照 `U_keys` 校验外键引用、`cascade_causes` 与列宽约束 |
| `allocated_ids` | `[实例标识…]`，可选字符串数组（允许 `[]`）；每项须匹配 `^[a-z][a-z0-9]*$`、长度 `<= 32` 且数组内互不重复，按数组顺序依次写入 `run_ident`（`seq = 1..k`，`allocated_for = 'GENERAL'`） |
| `executions` | `[预置执行记录…]`，可选对象数组（允许 `[]`）。每项允许键：`execution_id`（必填，匹配 `^[a-z][a-z0-9]*$` 且 `<= 32`，跨执行唯一；若未在 `allocated_ids` 中出现则按 `executions` 顺序自动补登进 `run_ident` 且 `allocated_for = 'EXECUTION'`，若已在 `allocated_ids` 中则直接关联该行）、`root_instance_id`（可选，若给出必须是与 `execution_id` 逐字相等的字符串）、`stage`（必填，匹配 `^[a-z][a-z0-9_]*$` 且 `<= 64`）、`entry_type`（必填，带版本静态类型名且必须在 `state.finalized` 中存在）、`status`（可选，默认 `"已创建"`，取值 `"已创建"` \| `"已就绪"` \| `"执行中"` \| `"已结束"`）、`outcome`（`status == "已结束"` 时必填且取 `"完成"` \| `"未完成"` \| `"已作废"`，其余状态禁写）、`superseded_by`（可选，仅 `outcome == "已作废"` 时可写，须指向 `state.executions` 中另一条不同 `execution_id`；落库时先插入全部 `run_execution` 行再回填 `superseded_by_id` 并禁止自指）、`plan`（`status` 为 `"已创建"` 时禁写；在 `3.3` 能力 `link.prepare_execution`、`link.get_plan` 下当 `status` 为 `"已就绪"` 或 `"执行中"` 时必填、`"已结束"` 时可选；在 `3.1`、`3.2` 能力下当 `status` 为 `"已就绪"`、`"执行中"`、`"已结束"` 时均为可选——`3.1`、`3.2` 尚未创建 `run_plan` 表，`TC-LINK-EXEC` 与 `TC-LINK` 用例不携带 `plan`，Java 预置器在 `3.1`、`3.2` 直接拒绝携带 `plan` 的预置状态；`3.3` 建出 `run_plan` 表后，凡给出 `plan` 的记录须通过 `baton-plan/1` 全层结构校验且 `plan.entry_type == entry_type`，规范化键序后存入 `run_plan.plan_json`，未给出 `plan` 的记录不写 `run_plan` 行） |

#### （三）全部 7 个能力、44 项 `(capability, error_code)` 映射与第 0–3 层检查先后顺序

| 能力 | 所属步骤 / 用例组 | 输入（除可选 `"state"` 外） | `ok` 的结果 | 错误码集合（共 44 项映射、14 种错误码） |
|---|---|---|---|---|
| `link.allocate_id`（分配全局标识） | `3.1` / `TC-LINK-EXEC` | `{}` 或 `{"count": 1..100}`（默认 `1`） | `{"ids": ["r01", …]}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_VALUE_INVALID`（3 项） |
| `link.create_execution`（创建单环节执行） | `3.1` / `TC-LINK-EXEC` | `{"stage": 环节标识, "entry_type": "def/…@版本"}` | `{"execution": {"execution_id": "r01", "root_instance_id": "r01", "stage": …, "entry_type": …, "status": "已创建"}}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`IDENTIFIER_INVALID`、`TYPE_INVALID`、`TYPE_BUILTIN`、`NOT_FINALIZED`、`VERSION_NOT_FOUND`、`STORAGE_CONFLICT`（9 项） |
| `link.get_execution`（读取执行记录） | `3.1` / `TC-LINK-EXEC` | `{"execution_id": 实例标识}` | `{"execution": {"execution_id": …, "root_instance_id": …, "stage": …, "entry_type": …, "status": …, "outcome"?: …, "superseded_by"?: …}}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`EXECUTION_NOT_FOUND`（5 项） |
| `link.void_execution`（作废执行记录） | `3.1` / `TC-LINK-EXEC` | `{"execution_id": 实例标识, "superseded_by"?: 实例标识}` | `{"execution": {"execution_id": …, "root_instance_id": …, "stage": …, "entry_type": …, "status": "已结束", "outcome": "已作废", "superseded_by"?: …}}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`EXECUTION_NOT_FOUND`、`EXECUTION_ALREADY_ENDED`（7 项） |
| `link.check`（链接解析与 `L1`/`L2` 校验） | `3.2` / `TC-LINK` | `{"entry_type": "def/…@版本"}` | 通过：`{"linked": true, "entry_type": "def/…@版本", "dependencies": [静态类型摘要…]}`；<br>不通过：`{"linked": false, "outcome": "执行未开始", "problems": [链接问题…]}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`TYPE_INVALID`、`TYPE_BUILTIN`、`NOT_FINALIZED`（6 项） |
| `link.prepare_execution`（链接并生成保存执行计划） | `3.3` / `TC-PLAN` | `{"stage": 环节标识, "entry_type": "def/…@版本"}` | 通过：`{"linked": true, "execution": {…, "status": "已就绪"}, "plan": <baton-plan/1 快照>}`；<br>不通过：`{"linked": false, "outcome": "执行未开始", "problems": [链接问题…]}`（不写库） | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`IDENTIFIER_INVALID`、`TYPE_INVALID`、`TYPE_BUILTIN`、`NOT_FINALIZED`、`STORAGE_CONFLICT`（8 项） |
| `link.get_plan`（读取已保存的执行计划快照） | `3.3` / `TC-PLAN` | `{"execution_id": 实例标识}` | `{"execution": {…}, "plan": <从 run_plan 原样读出的快照>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`（6 项） |

跨阶段规则归属说明：规范 `五、2–3` 中的多环节执行链定义、入口依据参数绑定上游输出及 `L3`（含 `S14`，“输入不匹配，交给前一环节”）归属计划 `8.1`；初始化登记素材文档（`4.1`）、建立 `run_instance` 行（`4.2`）、`run_problem` 落表（`4.4`）以及动态类型运行时链接检查 `D1`、`D2` 的实际执行与报错（`7.1`、`7.2`）归属对应后续阶段，本阶段 `3.3` 在执行计划快照中静态产出供 `D1`、`D2` 直接核对的 `static_types` 与 `dynamic_slots`。

多种错误并存时，严格按第 0–3 层顺序逐层检查（每层全量通过才进入下一层）：

0. **第 0 层：顶层 `input` 类型与前置 `state` 装入**：
   - 若顶层 `input` 不是 JSON 对象（如 `null`、`[]`、字符串、数值、布尔），不抛 `CaseStateError`，直接以空前置状态返回 `{"error": "FORMAT_STRUCTURE_INVALID"}`（执行前后状态均为空快照且一致）；
   - 若顶层 `input` 是 JSON 对象且含 `"state"` 键，先按第（二）部分校验并装入 `state`（不合规抛 `CaseStateError`）；记除去 `"state"` 键后的请求体字典为 `body`。
1. **第 1 层：顶层空对象与 `body` 外层结构、键检查**：
   - 有必填键的 6 个能力（除 `link.allocate_id` 外）若顶层 `input` 本身为空对象 `{}`，或任意能力 `body` 中存在值为 `null`、`[]`、`{}` 的键 → `FORMAT_STRUCTURE_INVALID`（`link.allocate_id` 无必填键，`input` 或 `body` 允许为 `{}`；若写 `"count": null` / `[]` / `{}` 仍报 `FORMAT_STRUCTURE_INVALID`；有必填键的能力若顶层 `input` 给出了合法 `"state"` 而未写业务键，即 `input` 非空而 `body` 为 `{}`，则不报结构错误，进入下方缺必填键检查报 `FORMAT_KEY_MISSING`）；
   - `body` 含该能力未声明的多余键 → `FORMAT_KEY_UNKNOWN`；
   - `body` 缺少该能力的必填键 → `FORMAT_KEY_MISSING`。
2. **第 2 层：参数词法与标量取值检查**（按下列固定参数先后逐个检查）：
   - `link.allocate_id`：`count`（若给出）须为非布尔整数且 `1 <= count <= 100`，否则报 `FORMAT_VALUE_INVALID`；
   - `link.create_execution` / `link.prepare_execution`：① 先查 `stage`（非字符串或不匹配 `^[a-z][a-z0-9_]*$` 报 `IDENTIFIER_INVALID`）；② 再查 `entry_type`（非字符串、`lex.type` 失败或动态类型 `{…}` 报 `TYPE_INVALID`；内置类型 `def/core/…` 报 `TYPE_BUILTIN`；不带版本的静态类型报 `NOT_FINALIZED`）；
   - `link.check`：按上述相同顺序查 `entry_type`（`TYPE_INVALID` → `TYPE_BUILTIN` → `NOT_FINALIZED`）；
   - `link.get_execution` / `link.get_plan`：查 `execution_id`（非字符串或不匹配 `^[a-z][a-z0-9]*$` 报 `EXECUTION_ID_INVALID`）；
   - `link.void_execution`：① 先查 `execution_id` 词法（`EXECUTION_ID_INVALID`）；② 再查可选 `superseded_by` 词法（`EXECUTION_ID_INVALID`）；③ 再查 `superseded_by == execution_id` 自指取代（报 `FORMAT_VALUE_INVALID`）。
3. **第 3 层：链接 / 业务状态检查与存储列宽约束检查**：
   - `link.create_execution`：① 查 `entry_type` 在已定稿版本（`status = 'FINAL'`）中是否存在，不存在报 `VERSION_NOT_FOUND`；② 查 `len(stage) <= 64` 且分配的 `ident` 长度 `<= 32`，超长整单回滚（不消耗 `run_ident`）并报 `STORAGE_CONFLICT`。
   - `link.get_execution`：按 `execution_id` 查 `run_execution`（须 `len(execution_id) <= 32` 且存在），不存在报 `EXECUTION_NOT_FOUND`。
   - `link.void_execution`：① 查目标 `execution_id` 存在，不存在报 `EXECUTION_NOT_FOUND`；② 若传了 `superseded_by`，查其存在，不存在报 `EXECUTION_NOT_FOUND`；③ 查目标执行 `status != "已结束"`，已结束（含完成、未完成、已作废）报 `EXECUTION_ALREADY_ENDED`。
   - `link.check`：运行依赖树解析与 `L1`、`L2` 校验，返回 `ok`（`linked: true` 或 `linked: false`）。
   - `link.prepare_execution`：① 先运行与 `link.check` 完全一致的依赖树解析与 `L1`、`L2` 校验——不通过时按规范 `五、11`“链接时出现的问题，执行不开始”直接返回 `{"ok": {"linked": false, "outcome": "执行未开始", "problems": […]}}`，不进入写库；② 链接通过后生成执行计划并在同一写事务内写入 `run_ident`、`run_execution`、`run_plan`，若 `len(stage) > 64` 违反 `VARCHAR(64)`，整单回滚（不消耗 `run_ident`）并报 `STORAGE_CONFLICT`。
   - `link.get_plan`：① 查 `execution_id` 在 `run_execution` 中存在，不存在报 `EXECUTION_NOT_FOUND`；② 查 `run_plan` 中存在该执行的计划快照，不存在（如处于 `"已创建"` 态）报 `PLAN_NOT_FOUND`。

#### （四）`3.2` 依赖树 `V2` 解析范围、`L1` 与 `L2` 判定及问题排序去重规则

1. **依赖树解析（`V2` 锁定范围）**：
   - 从入口 `def/…@版本` 出发，递归访问所有可达的 `FINAL` 静态类型版本。每个 `FINAL` 版本的类型依赖提取范围严格遵循 `V2`：① `params`（位置 `#$参数标识符`）；② `fields` 中带 `type` 且非动态类型 `{…}` 的字段（位置 `#字段标识符`）；③ `type_checks` 中 `form == "表达式"` 句法树内的全部类型字面量（位置 `#类型校验n`）；④ `fields` 各字段 `field_checks` 中 `form == "表达式"` 句法树内的全部类型字面量（位置 `#字段标识符/字段校验n`）。
   - **明确排除**：表达式文本字面量引号内的 `"def/…"`、自然语言校验文字、动态类型 `{X}`、引用目标 `ref_target` 以及传参 `arguments[*].value`。
   - **通过态 `dependencies` 输出**：依赖树中全部已解析 `FINAL` 静态类型（含入口自身）按不带版本的 `identifier` 字典序升序排列，每项键序固定为 `["type", "identifier", "version", "name", "deprecated"]`。
2. **`L1`（依赖树中的每个类型都存在且已定稿）**：
   - 入口 `entry_type` 在类型库中不存在对应的 `FINAL` 版本（含从未存在、仅有草稿、或该版本号不存在）：记一条 `L1` 问题，`at` 与 `target` 均为 `"<entry_type>"`。
   - 已解析 `FINAL` 版本 `P@v` 在上述 `V2` 成员位置 `M` 上引用的类型 `T` 为：① 不带版本号的静态类型 `def/…`（不向草稿内部递归）；② 不存在于 `FINAL` 的带版本静态类型 `def/…@k`；③ 不在 14 个内置类型中的 `def/core/…`——记一条 `L1` 问题，`at` 为 `"P@v#M"`，`target` 为 `T`。
   - 已标为 `deprecated: true`（`V9`）或版本号低于最新定稿版本（`V3` 落后状态，只要树内无版本冲突）的 `FINAL` 版本均合法通过 `L1` 并按记下的版本号继续向下解析。
   - `L1` 问题条目固定键序 `["rule", "kind", "at", "target", "hand_to", "outcome"]`：`{"rule": "L1", "kind": "版本不可用", "at": …, "target": …, "hand_to": "设计", "outcome": "执行未开始"}`。
3. **`L2`（同一个类型在整棵树里只有一个版本，`V6`）**：
   - 汇总依赖树遍历到的全部已解析 `FINAL` 静态类型节点 `(identifier, version)`（含入口自身；内置类型与触发 `L1` 的未解析目标不计入）。同一 `identifier` 出现 `>= 2` 个不同版本号时，每个冲突 `identifier` 记一条 `L2` 问题，`at` 固定为入口类型本身 `"<entry_type>"`，`versions` 按版本号升序排列；同一类型的同一版本在多条路径重复出现合法通过 `L2`。
   - `L2` 问题条目固定键序 `["rule", "kind", "at", "conflict_type", "versions", "hand_to", "outcome"]`：`{"rule": "L2", "kind": "版本冲突", "at": "<entry_type>", "conflict_type": "def/…", "versions": [1, 2], "hand_to": "设计", "outcome": "执行未开始"}`。
4. **多错并存收集、去重与排序**：
   - 遍历不在首处 `L1` 中止：所有可达 `FINAL` 分支完整遍历完毕，同时收集全部 `L1` 与已达节点上的全部 `L2`。
   - `L1` 按 `(at, target)` 去重，`L2` 按 `(at, conflict_type)` 唯一；最终 `problems` 按 `(rule, at, target 或 conflict_type)` 严格升序排列（`"L1"` 排在 `"L2"` 之前）。`problems` 非空时 `linked` 为 `false`、顶层 `outcome` 为 `"执行未开始"`。

#### （五）统一状态导出快照 `export_state()` 与执行后状态机械比对规则

1. **统一状态导出快照（`export_state()`）**：
   顶层固定键序 `["library", "allocated_ids", "executions"]`（**无独立的 `corrupted_finalized` 导出键**）：
   - `library`：`{"finalized": […], "designs": […]}`，其中 `finalized` 为库中全部 `status = 'FINAL'` 版本（即预置的 `state.finalized ∪ state.corrupted_finalized`）统一按 `(identifier, version)` 升序排列，`designs` 按创建先后排列；
   - `allocated_ids`：按 `run_ident.seq ASC` 读出的全部已分配标识列表（空时为 `[]`）；
   - `executions`：按 `run_execution.id ASC` 读出的全部执行记录列表（空时为 `[]`），每项固定规范键序为 `["execution_id", "root_instance_id", "stage", "entry_type", "status", "outcome"?, "superseded_by"?, "plan"?]`（`root_instance_id` 恒输出且等于 `execution_id`；`outcome` 仅 `"已结束"` 时输出；`superseded_by` 仅非空时输出；`plan` 仅 `run_plan` 存在对应行时输出——`3.1`、`3.2` 尚未建 `run_plan` 表故恒无 `plan` 键，`3.3` 建表后仅当 `run_plan` 存在该执行对应行时输出 `plan`）。
2. **执行后状态（Post-State）机械比对**：
   - 任何 `link.*` 能力执行前后，`after["library"] == before["library"]` 恒成立；
   - 只读能力（`link.get_execution`、`link.check`、`link.get_plan`）、报错返回 `{"error": …}` 的调用（含顶层非对象 `FORMAT_STRUCTURE_INVALID` 与 `STORAGE_CONFLICT` 回滚）、以及 `link.prepare_execution` 返回 `linked: false` 的调用，必须满足 `after == before`；
   - 写操作成功时，由 `before` 与 `res["ok"]` 机械构造唯一期望后状态并与 `after` 严格相等比较：
     - `link.allocate_id`：`ok["ids"]` 非空、互不重复且均不在 `before["allocated_ids"]` 中，`allocated_ids` 末尾追加 `ok["ids"]`，`executions` 不变；
     - `link.create_execution`：`execution_id` 不在 `before["allocated_ids"]` 中，`allocated_ids` 末尾追加该标识，`executions` 末尾追加 `ok["execution"]`（`status == "已创建"`，无 `plan`）；
     - `link.void_execution`：`allocated_ids` 不变（`G3`），`executions` 中匹配项原地更新为 `status: "已结束", outcome: "已作废"`（带可选 `superseded_by`），若原记录已有 `plan` 则在末尾原样保留 `plan`（`3.1` 阶段无 `run_plan` 表；`3.3` 建出 `run_plan` 表后须保持 `run_plan` 快照行原样不删改，由 `TC-PLAN-024` 及 `3.3` 串联测试真表验证 `V9`）；
     - `link.prepare_execution`（`linked: true`）：`execution_id` 不在 `before["allocated_ids"]` 中，`allocated_ids` 末尾追加该标识，`executions` 末尾追加在 `ok["execution"]`（`status == "已就绪"`）末尾附上 `"plan": ok["plan"]` 的记录。

#### （六）`baton-plan/1` 执行计划快照规范与规范 `五、3` 全部 7 项推导规则（计划 3.3）

1. **空数组保留与 10 个条件标量子键省略规则**：
   - **空数组一律保留 `[]`**：`baton-plan/1` 内全部数组键（`static_types`、`dynamic_slots`、`usages`、`source_path`、`arguments`、`type_plans`、`params`、`field_order`、`fields`、`checks`、表达式校验的 `used_fields`、`recursion_points`、`dependencies`、`from_path`）只要该键存在，元素为空时一律输出 `[]`，绝不省略。
   - **条件子键无值时省略，绝不写 `null`**：全格式仅以下 `10` 类条件键按条件出现，不满足条件时直接省略：
     1. `fields[*].dynamic_source`：仅当 `value_kind in {"动态值类型", "动态复合类型"}` 时写出；
     2. `fields[*].fill_mode`：仅当 `category == "值或引用"` 时写出（`category in {"定义", "复合"}` 时不写）；
     3. `checks[*].field`：仅当 `kind == "字段校验"` 时写出（`kind == "类型校验"` 时不写；`scope` 在类型校验中不省略，恒写 `"本身"`）；
     4. `checks[*].used_fields`：仅当 `form == "表达式"` 时写出（未用到本类型字段时写 `[]`；`form == "自然语言"` 时不写）；
     5. `checks[*].when.after_field`：`kind == "字段校验"` 时恒写所属字段名；`kind == "类型校验"` 且 `form == "表达式"` 且 `used_fields` 非空时写 `used_fields[-1]`；其余情况不写；
     6. `checks[*].when.condition`：仅当 `form == "表达式"` 时写出（`form == "自然语言"` 时不写）；
     7. `recursion_points[*].target_type`：仅当 `kind == "静态类型重入"` 时写出（`kind == "动态复合类型"` 时不写）；
     8. `dependencies[*].from_field` / `from_param`：二选一（`from_kind == "字段"` 写 `from_field`，`from_kind == "参数"` 写 `from_param`）；
     9. `dependencies[*].to_param`：仅当 `kind == "传参"` 时写出；
     10. `dependencies[*].defined_at`：仅当 `kind == "动态类型"` 时写出。

2. **全部 12 类对象的精确键序与排序表**：

| 对象路径 | 固定规范键序（带 `?` 为上述条件键，出现时严格处在该位置） | 元素排序规则 |
|---|---|---|
| 顶层 `plan` | `["format", "entry_type", "static_types", "dynamic_slots", "type_plans"]` | — |
| `static_types[*]` | `["type", "identifier", "version", "name", "deprecated"]` | 按 `identifier` 字典序升序 |
| `dynamic_slots[*]` | `["defined_at", "owner_type", "field", "definition_kind", "usages"]` | 按 `(owner_identifier, 定义字段 S4 序号)` 升序 |
| `dynamic_slots[*].usages[*]` | `["used_at", "owner_type", "field", "quantity", "source_path", "via_reference", "arguments"]` | 按 `(使用处 owner_identifier, 使用字段 S4 序号)` 升序 |
| `usages[*].arguments[*]` | `["param", "value", "value_type", "value_quantity"]` | 按使用处字段 `arguments` 定义顺序 |
| `type_plans[*]` | `["type", "identifier", "version", "name", "params", "field_order", "fields", "checks", "recursion_points", "dependencies"]` | 按 `identifier` 字典序升序（与 `static_types` 一一对应） |
| `type_plans[*].params[*]` | `["identifier", "quantity", "type", "passing_mode"]` | 按该类型 `params` 定义顺序 |
| `type_plans[*].fields[*]` | `["identifier", "quantity", "category", "value_kind", "target", "dynamic_source"?, "fill_mode"?]` | 按该类型 `fields` 的 `S4` 定义顺序 |
| `type_plans[*].checks[*]` | `["at", "kind", "field"?, "scope", "form", "judge", "used_fields"?, "when"]` | 先按 `S4` 字段序排列各字段的 `field_checks`（字段内按序号 `1..m`），再排列 `type_checks`（按序号 `1..k`） |
| `checks[*].when` | `["trigger", "after_field"?, "condition"?]` | — |
| `type_plans[*].recursion_points[*]` | `["at", "field", "kind", "target_type"?, "compare_with"]` | 按所在字段 `field` 的 `S4` 定义顺序 |
| `type_plans[*].dependencies[*]` | `["kind", "from_kind", "from_field"?, "from_param"?, "from_path", "to_field", "to_param"?, "defined_at"?]` | 先按 `to_field` 的 `S4` 字段顺序；**同一 `to_field` 存在多条边时，严格按 `"动态类型"` → `"引用"` → `"传参"`（按该字段 `arguments` 定义序）排列** |

3. **`baton-plan/1` 完整 JSON 快照示例**（零省写自包含双类型示例，完整呈现动态值类型 `fill_mode: "运行时确定"`、字段校验与类型校验 `scope: "本身"`、静态类型重入与动态复合类型两类非空 `recursion_points`，以及同级字段与参数两类 `dependencies`）：

```json
{
  "format": "baton-plan/1",
  "entry_type": "def/demo/plan_entry@1",
  "static_types": [
    {
      "type": "def/demo/plan_entry@1",
      "identifier": "def/demo/plan_entry",
      "version": 1,
      "name": "示例入口",
      "deprecated": false
    },
    {
      "type": "def/demo/plan_step@1",
      "identifier": "def/demo/plan_step",
      "version": 1,
      "name": "示例步骤",
      "deprecated": false
    }
  ],
  "dynamic_slots": [
    {
      "defined_at": "def/demo/plan_step@1#val_def",
      "owner_type": "def/demo/plan_step@1",
      "field": "val_def",
      "definition_kind": "值类型定义",
      "usages": [
        {
          "used_at": "def/demo/plan_step@1#metric",
          "owner_type": "def/demo/plan_step@1",
          "field": "metric",
          "quantity": "必填",
          "source_path": [
            "val_def"
          ],
          "via_reference": false,
          "arguments": []
        }
      ]
    },
    {
      "defined_at": "def/demo/plan_step@1#sub_def",
      "owner_type": "def/demo/plan_step@1",
      "field": "sub_def",
      "definition_kind": "复合类型定义",
      "usages": [
        {
          "used_at": "def/demo/plan_step@1#sub",
          "owner_type": "def/demo/plan_step@1",
          "field": "sub",
          "quantity": "可选",
          "source_path": [
            "sub_def"
          ],
          "via_reference": false,
          "arguments": [
            {
              "param": "tag",
              "value": "{$scope_tag}",
              "value_type": "def/core/text",
              "value_quantity": "必填"
            }
          ]
        }
      ]
    }
  ],
  "type_plans": [
    {
      "type": "def/demo/plan_entry@1",
      "identifier": "def/demo/plan_entry",
      "version": 1,
      "name": "示例入口",
      "params": [],
      "field_order": [
        "title",
        "step"
      ],
      "fields": [
        {
          "identifier": "title",
          "quantity": "必填",
          "category": "值或引用",
          "value_kind": "内置值类型",
          "target": "def/core/text",
          "fill_mode": "抽取"
        },
        {
          "identifier": "step",
          "quantity": "必填",
          "category": "复合",
          "value_kind": "静态复合类型",
          "target": "def/demo/plan_step@1"
        }
      ],
      "checks": [
        {
          "at": "def/demo/plan_entry@1#title/字段校验1",
          "kind": "字段校验",
          "field": "title",
          "scope": "本身",
          "form": "表达式",
          "judge": "系统",
          "used_fields": [
            "title"
          ],
          "when": {
            "trigger": "本字段处理完毕后立即判定",
            "after_field": "title",
            "condition": "本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"
          }
        }
      ],
      "recursion_points": [
        {
          "at": "def/demo/plan_entry@1#step",
          "field": "step",
          "kind": "静态类型重入",
          "target_type": "def/demo/plan_step@1",
          "compare_with": "该静态类型上一次出现的实例"
        }
      ],
      "dependencies": [
        {
          "kind": "传参",
          "from_kind": "字段",
          "from_field": "title",
          "from_path": [
            "title"
          ],
          "to_field": "step",
          "to_param": "scope_tag"
        }
      ]
    },
    {
      "type": "def/demo/plan_step@1",
      "identifier": "def/demo/plan_step",
      "version": 1,
      "name": "示例步骤",
      "params": [
        {
          "identifier": "scope_tag",
          "quantity": "必填",
          "type": "def/core/text",
          "passing_mode": "按值"
        }
      ],
      "field_order": [
        "val_def",
        "metric",
        "sub_def",
        "sub"
      ],
      "fields": [
        {
          "identifier": "val_def",
          "quantity": "必填",
          "category": "定义",
          "value_kind": "值类型定义",
          "target": "def/core/value_type_def"
        },
        {
          "identifier": "metric",
          "quantity": "必填",
          "category": "值或引用",
          "value_kind": "动态值类型",
          "target": "{val_def}",
          "dynamic_source": "def/demo/plan_step@1#val_def",
          "fill_mode": "运行时确定"
        },
        {
          "identifier": "sub_def",
          "quantity": "必填",
          "category": "定义",
          "value_kind": "复合类型定义",
          "target": "def/core/composite_type_def"
        },
        {
          "identifier": "sub",
          "quantity": "可选",
          "category": "复合",
          "value_kind": "动态复合类型",
          "target": "{sub_def}",
          "dynamic_source": "def/demo/plan_step@1#sub_def"
        }
      ],
      "checks": [
        {
          "at": "def/demo/plan_step@1#类型校验1",
          "kind": "类型校验",
          "scope": "本身",
          "form": "表达式",
          "judge": "系统",
          "used_fields": [
            "metric"
          ],
          "when": {
            "trigger": "字段就绪后立即判定",
            "after_field": "metric",
            "condition": "用到的字段均已处理完毕且无待引导、受阻、暂缺"
          }
        }
      ],
      "recursion_points": [
        {
          "at": "def/demo/plan_step@1#sub",
          "field": "sub",
          "kind": "动态复合类型",
          "compare_with": "路径上最近的动态复合类型实例"
        }
      ],
      "dependencies": [
        {
          "kind": "动态类型",
          "from_kind": "字段",
          "from_field": "val_def",
          "from_path": [
            "val_def"
          ],
          "to_field": "metric",
          "defined_at": "def/demo/plan_step@1#val_def"
        },
        {
          "kind": "动态类型",
          "from_kind": "字段",
          "from_field": "sub_def",
          "from_path": [
            "sub_def"
          ],
          "to_field": "sub",
          "defined_at": "def/demo/plan_step@1#sub_def"
        },
        {
          "kind": "传参",
          "from_kind": "参数",
          "from_param": "scope_tag",
          "from_path": [
            "$scope_tag"
          ],
          "to_field": "sub",
          "to_param": "tag"
        }
      ]
    }
  ]
}
```

4. **规范 `五、3`“准备”全部 7 项内容的精确推导算法**：
   - **① 参数的传递方式（`S10`）**：在依赖树全部已定稿静态类型上做自下而上不动点求值：列表参数 `p` 被本类型某字段直接用作 `ref_target == "$p"`（含入口类型自身带列表参数并用作引用目标，如 `def/sample/chain/appraisal@1#$projects`），或在静态复合字段传参中以**整张列表参数 `"{$p}"`**（正则 `^\{\$([a-z][a-z0-9_]*)\}$`）转交给下层已判为 `"按引用"` 的参数时，判 `"按引用"`；其余参数一律判 `"按值"`。注意传参为参数子字段路径（如 `"{$team.members}"`）时，传入的是复合参数内部列表字段而非转交列表参数本身，上层复合参数 `$team` 仍判 `"按值"`。
   - **② 字段的处理顺序（`S4`）**：`field_order` 直接取该类型定义中 `fields` 数组的字段 `identifier` 顺序。
   - **③ 字段的类别划分与填写方式（`五、4`、`五、8`、`DEC-20261216-02`）**：
     - 写有 `ref_target` → `category: "值或引用"`, `value_kind: "引用"`, `target: ref_target`, `fill_mode: "选择"`；
     - `type` 为 `{path}` 且沿 `S16` 解析到 `def/core/value_type_def` → `category: "值或引用"`, `value_kind: "动态值类型"`, `target: "{path}"`, `dynamic_source: "def/…@版本#定义字段"`, **`fill_mode` 无条件为 `"运行时确定"`**（即使自身带有 `{本字段} 属于 {集合}` 校验也不在静态期判 `"选择"` 或 `"抽取"`）；
     - `type` 为 6 种内置值类型（`text`、`number`、`time_point`、`time_span`、`relative_time`、`boolean`）→ `category: "值或引用"`, `value_kind: "内置值类型"`, `target: type`；当 `type == "def/core/boolean"`，或存在至少一条 `form == "表达式"` 且 `scope in {"本身", "每项"}` 的字段校验在剥去最外层任意多层 `{"group": …}` 括号结点后根结点恰好为 `op == "属于"`、`left == {"name": [本字段标识符]}`、`right` 为集合字面量 `{"literal": "set", …}` 时，`fill_mode` 为 `"选择"`，否则（含与 `且`/`或`/`非` 组合、`不属于`、`等于`、右边是列表参数/列表字段/时间段/类型字面量、左边非本字段、或自然语言校验）为 `"抽取"`；
     - `type` 为 `def/core/value_type_def` 或 `def/core/composite_type_def` → `category: "定义"`, `value_kind: "值类型定义"` 或 `"复合类型定义"`, `target: type`（不写 `fill_mode`）；
     - `type` 为静态复合类型 `def/…@版本` → `category: "复合"`, `value_kind: "静态复合类型"`, `target: "def/…@版本"`（不写 `fill_mode`）；
     - `type` 为 `{path}` 且沿 `S16` 解析到 `def/core/composite_type_def` → `category: "复合"`, `value_kind: "动态复合类型"`, `target: "{path}"`, `dynamic_source: "def/…@版本#定义字段"`（不写 `fill_mode`）。
   - **④ 每条校验由谁判、何时判（原则 5、`五、4`、`五、7`、`DEC-20261216-02`）**：
     - `judge`：`form == "表达式"` → `"系统"`；`form == "自然语言"` → `"AI"`。
     - `used_fields`（仅 `form == "表达式"` 输出，无本类型字段时写 `[]`）：从表达式句法树的全部 `{"name": segs}` 结点中过滤掉以 `"$"` 开头的依据参数（文本字面量引号内的 `"{…}"` 自然不含在内），取首段本类型字段名 `segs[0]` 按本类型 `S4` 字段定义顺序去重排列。
     - `when` 全部 13 个分支：

| 校验类别 | 细分条件 | `when.trigger` | `when.after_field` | `when.condition` |
|---|---|---|---|---|
| 表达式类型校验 | `used_fields` 非空（末项 `L = used_fields[-1]`） | `"字段就绪后立即判定"` | `L` | `"用到的字段均已处理完毕且无待引导、受阻、暂缺"` |
| 表达式类型校验 | `used_fields == []`（仅引用 `$参数` 或字面量） | `"实例开始时立即判定"` | 不写 | `"用到的字段均已处理完毕且无待引导、受阻、暂缺"` |
| 表达式字段校验（字段 `f`） | `f.category == "定义"`（`scope == "本身"`） | `"本字段生成定义数据后立即判定"` | `f` | `"本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"` |
| 表达式字段校验（字段 `f`） | `f` 为列表且 `scope == "每项"` | `"本字段每项处理完毕后立即判定"` | `f` | `"当前项及用到的字段均已处理完毕且无待引导、受阻、暂缺"` |
| 表达式字段校验（字段 `f`） | 其余（非列表 `scope == "本身"`，或列表 `scope == "整体"`） | `"本字段处理完毕后立即判定"` | `f` | `"本字段及用到的字段均已处理完毕且无待引导、受阻、暂缺"` |
| 自然语言字段校验（字段 `f`） | `f.category == "值或引用"` 且 `scope == "本身"` | `"内容通过类型检查之后"` | `f` | 不写 |
| 自然语言字段校验（字段 `f`） | `f.category == "值或引用"` 且 `scope == "每项"` | `"每项内容通过类型检查之后"` | `f` | 不写 |
| 自然语言字段校验（字段 `f`） | `f.category == "值或引用"` 且 `scope == "整体"` | `"全部项通过类型检查之后"` | `f` | 不写 |
| 自然语言字段校验（字段 `f`） | `f.category == "复合"` 且非列表（`scope == "本身"`） | `"定位出处之后、进入下层实例之前"` | `f` | 不写 |
| 自然语言字段校验（字段 `f`） | `f.category == "复合"` 且列表 `scope == "整体"` | `"列项通过列全核验之后、进入下层实例之前"` | `f` | 不写 |
| 自然语言字段校验（字段 `f`） | `f.category == "复合"` 且列表 `scope == "每项"` | `"列项通过列全核验之后、该项进入下层实例之前"` | `f` | 不写 |
| 自然语言字段校验（字段 `f`） | `f.category == "定义"` | `"生成定义数据之后、静态语义检查之前"` | `f` | 不写 |
| 自然语言类型校验 | 全部情况 | `"全部字段处理完后、还原检查之前"` | 不写 | 不写 |

   - **⑤ 动态类型的槽位（`S16`、`D1`、`D2`）**：
     - 顶层 `static_types` 按 `identifier` 升序固化整棵依赖树的全部已定稿静态类型及锁定版本（供 `D1` 核对）。
     - 扫描依赖树中全部定义字段（`value_type_def` → `"值类型定义"`，`composite_type_def` → `"复合类型定义"`）建立槽位 `defined_at = "<owner_type>#<def_field>"`（无字段使用时照常保留且 `usages: []`）；对每个 `type` 为 `"{seg_1...seg_m}"` 的字段，沿 `S16` 路径逐段解析至定义字段槽位——中间段 `seg_1 .. seg_{m-1}` 中只要至少有一段是带 `ref_target` 的引用字段（含链式引用或引用列表参数 `$p`），`via_reference` 为 `true`，否则为 `false`；同时静态预解析使用处每条 `arguments` 的 `value_type`（内置类型写不带版本的全名，可为 6 种内置值类型或 `def/core/field`、`def/core/list_spec`、`def/core/param`、`def/core/argument`、`def/core/check` 这 5 种内置定义部件复合类型——例如将 `{dyn_def.fields}` 传参给动态复合字段时记为 `"def/core/field"`，参数类型兼容留待运行时 `D2` 核对；静态复合类型写带版本的 `def/…@版本`）与 `value_quantity`（`"必填"` | `"可选"` | `"列表"`；无传参时 `arguments: []`，供 `D2` 核对）。
   - **⑥ 可能的递归点（`五、3`、`五、10`）**：
     - 在依赖树上构造**静态复合子实例包含有向图** $G_{\text{comp}}$：仅当 `U@v` 存在类型为静态复合类型 `W@z` 的字段时连边 `U@v → W@z`（`params` 参数类型、校验表达式类型字面量、`ref_target` 引用字段、内置值类型、定义类型、动态值类型均不进入 $G_{\text{comp}}$）。记 $\text{HasDynComp}(T)$ 表示 $T$ 含至少一个动态复合类型字段，$\text{CanReachDynComp}(T)$ 表示在 $G_{\text{comp}}$ 中从 $T$ 经 `0` 条或多条边可到达满足 $\text{HasDynComp}(W)$ 的类型 $W$。
     - 若 $\neg \text{CanReachDynComp}(\text{entry\_type})$，全树所有类型的 `recursion_points` 均为 `[]`（如 `portfolio@1`、`review@1`）；若 $\text{CanReachDynComp}(\text{entry\_type})$ 为真，则对树中每个类型 $A$ 按 `S4` 扫描其复合字段 `A#f`：若 `value_kind == "动态复合类型"`，记 `kind: "动态复合类型", compare_with: "路径上最近的动态复合类型实例"`（如 `outline@1#sections`；`event@1` 的 `#detail` 与 `#related` 共 2 处，且 `#witnesses -> person@1` 因 $\neg\text{CanReachDynComp}$ 排除）；若 `value_kind == "静态复合类型"`（目标 $B$）且 $\text{CanReachDynComp}(B)$ 为真，记 `kind: "静态类型重入", target_type: B, compare_with: "该静态类型上一次出现的实例"`（如 `goal@1#scenario_effects -> scenario_effect@1` 与 `scenario_effect@1#scene`，其余 4 处静态复合分支排除）。
   - **⑦ 依赖关系（`五、15`、`G2`）**：
     - 按 `to_field` 的 `S4` 顺序、同一 `to_field` 内严格按 **`"动态类型"` → `"引用"` → `"传参"`（按 `arguments` 定义序）** 记录三类重新生成依赖边（不含校验表达式对前序字段的引用）：① `"动态类型"`（`type` 为 `"{seg_1...seg_m}"`，`from_kind: "字段"`, `from_field: seg_1`, `from_path: [seg_1, …, seg_m]`, `defined_at`）；② `"引用"`（`ref_target` 指向前序列表字段 `g` 或列表参数 `$p`）；③ `"传参"`（`arguments[*].value` 句法树为 `{"name": segs}` 时记录首段字段或 `$参数` 及 `from_path: segs`, `to_param`；字面量与集合传参不建边）。
   - **⑧ 随执行保存快照不变（`V9`、`R5`）**：`link.prepare_execution` 在链接通过时将 `baton-plan/1` 快照持久化写入 `run_plan.plan_json`；`link.get_plan` 直接从 `run_plan.plan_json` 原样反序列化返回，不随事后类型库升版、标为 `deprecated` 或执行作废而重算改变。

### 8. 运行底座（计划 4.1–4.6）

本小节的用例按实现步骤拆分为六组互不重叠的独立用例组，一个用例组只属于一步，全部 `23` 个新增能力均归属验证台第 6 层“运行原子”（`CapabilityLayer.RUNTIME_ATOM`）：

#### （一）六个用例组与 `4.1`–`4.6` 步骤、建表边界及跨步演进约定

| 计划步骤 | 用例组文件路径 | `group` | `title` | `spec_version` | 包含的全部 `capability`（共 `23` 个） | 该步建表 / 改表边界 | 参考实现模块 |
|---|---|---|---|---|---|---|---|
| `4.1` | `server/src/test/resources/lang/TC-SRC.json` | `TC-SRC` | `素材文档登记与字符位置读取` | `"9.18"` | `src.register_doc`、`src.read_doc`、`src.list_docs`、`src.update_doc`、`src.delete_doc`（`5` 个） | 仅新建 `run_material_doc` | `reference_src.py` |
| `4.2` | `server/src/test/resources/lang/TC-INST.json` | `TC-INST` | `实例、字段状态与提取结果存储` | `"9.18"` | `inst.create_root`、`inst.create_child`、`inst.append_material`、`inst.put_field`、`inst.complete`、`inst.void_subtree`、`inst.get`（`7` 个） | 新建 `run_instance`、`run_instance_material`、`run_field_state`、`run_field_value`、`run_value_source` | `reference_inst.py` |
| `4.3` | `server/src/test/resources/lang/TC-EVAL.json` | `TC-EVAL` | `表达式求值` | `"9.18"` | `eval.expression`（`1` 个） | 纯内存求值，不建表、无 `"state"` | `reference_eval.py` |
| `4.4` | `server/src/test/resources/lang/TC-PROB.json` | `TC-PROB` | `问题表配置、问题记录与字段状态联动` | `"9.18"` | `prob.table_config`、`prob.record`、`prob.append_step`、`prob.resolve`、`prob.get`、`prob.list`（`6` 个） | 新建 `run_problem`、`run_problem_material`、`run_problem_step`，并为 `run_field_state`、`run_field_value` 补加指向 `run_problem(id)` 的外键 | `reference_prob.py` |
| `4.5` | `server/src/test/resources/lang/TC-AI.json` | `TC-AI` | `AI 调用框架、假 AI 脚本与留痕缓存` | `"9.18"` | `ai.validate_script`、`ai.call`、`ai.call_sequence`（`3` 个） | 新建 `ai_cache`，并为既有 `ai_call_log` 增加框架列与外键/检查约束 | `reference_ai.py` |
| `4.6` | `server/src/test/resources/lang/TC-SRC-LOC.json` | `TC-SRC-LOC` | `原文引文机械定位与素材位置生成` | `"9.18"` | `src.locate_quote`（`1` 个） | 不新建表，只读复用 `4.1` 的 `run_material_doc` | `reference_src.py` |

跨步骤迁移演进与后向兼容规则：

1. **按能力族隔离状态预置器与导出快照键集合**：
   - `src.*`（`4.1` 与 `4.6`）：前置 `state` 仅允许 `{"finalized", "designs", "allocated_ids", "executions", "material_docs"}`；`export_state()` 固定输出 `["library", "allocated_ids", "executions", "material_docs"]`，只查询 `type_*`、`run_ident`、`run_execution`、`run_plan`、`run_material_doc`。即使后续 `4.2`、`4.4`、`4.5`、`7.1` 合入新表，`src.*` 的状态预置与导出输出完全不变。
   - `inst.*`（`4.2`）：前置 `state` 仅允许在 `src.*` 基础上增加 `"instances"`；`export_state()` 固定输出 `["library", "allocated_ids", "executions", "material_docs", "instances"]`。
   - `eval.expression`（`4.3`）、`prob.table_config`（`4.4`）、`ai.validate_script`（`4.5`）：纯内存无状态能力，不接受 `"state"` 键（传入 `"state"` 一律按 `FORMAT_KEY_UNKNOWN` 拒绝）。
   - `prob.record` / `append_step` / `resolve` / `get` / `list`（`4.4`）：前置 `state` 允许在 `inst.*` 基础上增加 `"problems"`；`export_state()` 固定输出 `["library", "allocated_ids", "executions", "material_docs", "instances", "problems"]`。
   - `ai.call` / `ai.call_sequence`（`4.5`）：只依赖 `run_execution`（可选关联 `ai_call_log.execution_id`）及 `ai_provider_config`、`ai_model_instance`、`ai_cache`、`ai_call_log`，不依赖 `run_instance` 或 `run_problem`；前置 `state` 允许 `{"finalized", "designs", "allocated_ids", "executions", "model_instances", "ai_cache", "ai_call_logs"}`；`export_state()` 固定输出 `["library", "allocated_ids", "executions", "model_instances", "ai_cache", "ai_call_logs"]`。
2. **`4.2` 与 `4.4` 关于 `blocked_by_problem_id` 外键的无损演进**：
   - `4.2` 建 `run_field_state` 与 `run_field_value` 时保留 `blocked_by_problem_id BIGINT NULL` 列及 `chk_run_field_state_status`、`chk_run_field_value_status` 检查约束，但 `4.2` 尚未建 `run_problem` 表，因此 `4.2` 的 `inst.put_field` 与 `TC-INST.json` 预置状态只使用 `"待处理"`、`"已确认"`、`"待引导"`、`"暂缺"` 四种状态（`blocked_by_problem_id` 恒为 `NULL`），绝不写入任何悬空的假 `problem_id`；在 `inst.put_field` 中直接传 `"status": "受阻"` 报 `FORMAT_VALUE_INVALID`（因字段置为 `"受阻"` 必须由交给设计的问题驱动）。
   - `4.4` 建出 `run_problem` 表后，仅通过标准 `ALTER TABLE ... ADD CONSTRAINT ... FOREIGN KEY (blocked_by_problem_id) REFERENCES run_problem (id)` 补上外键（不执行 `DROP CHECK`）：`TC-INST.json` 中全部行 `blocked_by_problem_id IS NULL` 继续通过，而 `"受阻（由哪个问题）"` 的写入、外键保护与读出在 `4.4` 的 `TC-PROB.json` 中基于真实 `run_problem` 行完整验证。
3. **`4.2` 与 `7.1` 关于定义数据实例（`R6`）和 `run_dynamic_type` 的无损演进**：
   - 按 `docs/design/db-schema.md` 原则 `R6`（“动态定义的定义数据存成实例。它的类型指向内置的 `value_type_def` 或 `composite_type_def`，各字段存在字段值里”），7 个内置定义及部件复合类型（`def/core/value_type_def`、`def/core/composite_type_def`、`def/core/field`、`def/core/list_spec`、`def/core/param`、`def/core/argument`、`def/core/check`）本身已在 `type_version` 表中（`status = 'BUILTIN', category = 'COMPOSITE'`）。因此在 `4.2` 中，定义数据实例直接走 `type_kind = 'STATIC_OR_BUILTIN'` + `type_version_id` 外键完成真表持久化与还原；
   - `run_instance.dynamic_type_id BIGINT NULL`（对应 `type_kind = 'DYNAMIC'`，即动态复合类型生成的业务实例）在 `4.2` 恒为 `NULL`，留待 `7.1` 建出 `run_dynamic_type` 表后用 `ALTER TABLE run_instance ADD CONSTRAINT fk_run_instance_dynamic_type FOREIGN KEY (dynamic_type_id) REFERENCES run_dynamic_type (id)` 补上外键，`TC-INST.json` 全程零影响。
4. **`4.5` 对既有直调日志及后续新增 AI 调用种类的前向兼容**：
   - `ai_call_log` 新增的 `call_kind`、`prompt_version`、`fingerprint`、`execution_id`、`instance_position` 均为 `NULL` 默认值，`cache_hit` 为 `NOT NULL DEFAULT 0`，并由 `chk_ai_call_log_framework` 区分直调调试日志（`call_kind IS NULL`）与框架调用日志（`call_kind IS NOT NULL`），既有直调写入无需修改即可继续落表；
   - `TC-AI.json` 测试 `AI_CALL_KIND_UNSUPPORTED` 时专门使用不在规范第六部分 17 种调用清单内的非法调用名（如 `"自由聊天"`、`"全文翻译"`），而不使用阶段 5–7 将在同一框架注册的规范调用名（如 `"选择"`、`"列项"`），从而保证阶段 5–7 注册新调用种类后已封板的 `TC-AI.json` 依然全部通过。

#### （二）阶段 4 运行表精确 DDL 与职责分工（对应 `docs/design/db-schema.md` 第四节与原则 `R1`–`R7`）

对 `docs/design/db-schema.md` 第四节留给 `4.0` 的设计项（字段级状态与逐项提取结果是否分表）的正式结论：**采用“`run_field_state`（实例字段级整体状态表，每实例每字段固定 1 行） + `run_field_value`（提取结果表，每条已落地提取结果 1 行） + `run_value_source`（出处素材位置与推断依据表）”分表结构，同时严格按 `R1` 将列表中的每一项（含复合列表项、值类型列表项与引用列表项）在 `run_instance` 中各登记一行全局唯一标识节点。** 该结构无损区分并按外键完整还原以下全部运行态情形：
1. **字段尚未处理**：`run_field_state.status = 'PENDING'`（`"待处理"`），`run_field_value` 为 `0` 行；
2. **可选字段已确认无值（`空`）与列表字段已确认 `0` 项（`[]`）**：`run_field_state.status = 'CONFIRMED'`（`"已确认"`），`run_field_value` 为 `0` 行（按字段在类型定义中的 `quantity` 是 `"可选"` 还是 `"列表"` 无歧义还原为可选空值或空列表 `[]`）；
3. **列表字段在列项 / 列全核验阶段因 `重复`（规范 `G1`：有重复的列表不会落地）、`未列全` 或少于 `min_items`（`缺失`）而未落地**：`run_field_value` 严格保持 `0` 行（`G1` 零脏项落表，候选项出处仅记在 `run_problem_material`），而 `run_field_state` 准确记录列表整体处于 `'BLOCKED'`（`"受阻"`，关联 `blocked_by_problem_id`）、`'AWAITING_GUIDE'`（`"待引导"`）或 `'MISSING_TEMP'`（`"暂缺"`，含 `missing_provided_by` 与 `missing_provide_when`）；
4. **已落地的单个值或列表各项**：`run_field_value` 每行纯正对应规范 `五、2` 的一个 `提取结果 = 值 出处 状态`（无任何 `NULL` 哨兵空行），并且因为值类型列表项与引用列表项也在 `run_instance` 中拥有 `node_kind = 'LIST_ITEM_LEAF'` 的全局唯一 `ident` 行（通过 `list_item_instance_id` 关联），任何下游引用字段（含引用值类型列表项、引用复合列表项及链式引用）一律通过 `ref_instance_id -> run_instance(id)` 外键关联（`R1`、`R3`），`G2`（“没有作废的引用不会指向已作废的实例”）可直接用单条 SQL 关联 `run_instance.voided` 核验。

所有 DDL 沿用统一约定（同时兼容 MySQL InnoDB 与 H2 `MODE=MySQL;DATABASE_TO_LOWER=TRUE`）：`BIGINT` 自增主键 `id`、每列写 `COMMENT`、外键零 `ON DELETE`/`ON UPDATE` 级联动作、`CHECK` 不引用自增主键 `id`、可空列在 `CHECK` 的非空分支一律显式写 `IS NOT NULL` 防 SQL 三值逻辑逃逸、`ALTER TABLE` 拆为单动作独立语句、注释不写死带版本号的规范或计划文件名。

1. **步骤 `4.1` 建表：`run_material_doc`（素材文档表）**

```sql
CREATE TABLE run_material_doc (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    doc_no INT NOT NULL COMMENT '执行内递增文档序号，从1开始，对应素材位置 src/dN 中的 N(一、3)',
    source_kind VARCHAR(16) NOT NULL COMMENT '文档来源: RAW_DATA 原始数据 | USER_SUPPLEMENT 用户补充',
    content LONGTEXT NOT NULL COMMENT '文档原文全文(R4 登记后永不修改)',
    char_count INT NOT NULL COMMENT '按Unicode码点计的字符总数(>=1，供 src/dN/起~止 边界校验)',
    replaces_doc_id BIGINT NULL COMMENT '原始数据变更时所替换的本执行旧文档(run_material_doc.id，仅 RAW_DATA 可填，R4)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '登记时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_material_doc_no UNIQUE (execution_id, doc_no),
    CONSTRAINT uk_run_material_doc_replaces UNIQUE (replaces_doc_id),
    CONSTRAINT fk_run_material_doc_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_material_doc_replaces FOREIGN KEY (replaces_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT chk_run_material_doc_no CHECK (doc_no >= 1),
    CONSTRAINT chk_run_material_doc_char_count CHECK (char_count >= 1),
    CONSTRAINT chk_run_material_doc_source CHECK (
        (source_kind = 'RAW_DATA')
        OR (source_kind = 'USER_SUPPLEMENT' AND replaces_doc_id IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行素材文档(一、3，R4，R7)：按进入顺序编号 src/dN，登记后永不修改或删除';
```

- **数据库保证与程序保证分工（`4.1`）**：
  - 数据库保证：同一执行内 `doc_no` 唯一且 `>= 1`（`uk_run_material_doc_no`、`chk_run_material_doc_no`）；`char_count >= 1`；同一旧文档最多被直接替换一次（`uk_run_material_doc_replaces`）；用户补充文档不能带 `replaces_doc_id`（`chk_run_material_doc_source`）；关联执行与被替换文档真实存在且不可物理删除（外键无 `ON DELETE`）。
  - 程序保证：`doc_no` 在执行内从 `1` 连续递增；`char_count` 精确等于 `content` 的 Unicode 码点总数（`<= 2147483647`）且 `content` 至少含 `1` 个非空白字符、不含 `\u0000`；`replaces_doc_id` 指向同一 `execution_id` 下已存在的 `RAW_DATA` 文档且 `replaces_doc_id <> id`；已登记文档拒绝任何 `UPDATE` / `DELETE`（`R4`、`R7`）。

2. **步骤 `4.2` 建表：`run_instance`、`run_instance_material`、`run_field_state`、`run_field_value`、`run_value_source`**

```sql
CREATE TABLE run_instance (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    ident VARCHAR(32) NOT NULL COMMENT '全局唯一实例或列表项标识(一、1，一、3，R1，G3)',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    parent_instance_id BIGINT NULL COMMENT '上层实例(run_instance.id)；根实例为空(R3)',
    parent_field_ident VARCHAR(64) NULL COMMENT '挂在上层实例的哪个字段下；根实例为空(R3)',
    item_seq INT NULL COMMENT '作为列表项时在列表中的顺序，从1开始；根实例及非列表子实例为空',
    node_kind VARCHAR(24) NOT NULL COMMENT '节点类别: COMPOSITE 复合或定义数据实例 | LIST_ITEM_LEAF 值或引用列表项节点(R1)',
    type_kind VARCHAR(24) NULL COMMENT 'COMPOSITE 时的类型来源: STATIC_OR_BUILTIN(type_version.id) | DYNAMIC(7.1 run_dynamic_type.id)；LIST_ITEM_LEAF 为空',
    type_version_id BIGINT NULL COMMENT 'STATIC_OR_BUILTIN 时指向的类型版本(type_version.id，含定稿静态类型及R6内置定义复合类型)',
    dynamic_type_id BIGINT NULL COMMENT 'DYNAMIC 时指向的动态类型(7.1 建 run_dynamic_type 后加外键)',
    status VARCHAR(16) NOT NULL COMMENT '处理状态: PROCESSING 处理中 | COMPLETED 已完成(G4 处理完不再改)',
    voided TINYINT NOT NULL DEFAULT 0 COMMENT '是否已作废(五、15，R2): 0未作废, 1已作废',
    active_marker TINYINT NULL COMMENT '未作废为1，已作废为空；配合唯一键约束同一列表槽位至多一个活跃项',
    void_reason VARCHAR(255) NULL COMMENT '作废原因；仅 voided=1 非空',
    voided_by_instance_id BIGINT NULL COMMENT '引起本次作废的新生成起点实例(run_instance.id)；仅 voided=1 可填',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    completed_at DATETIME NULL COMMENT '处理完成时间，仅 status=COMPLETED 非空',
    voided_at DATETIME NULL COMMENT '作废时间，仅 voided=1 非空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_instance_ident UNIQUE (ident),
    CONSTRAINT uk_run_instance_active_list_item UNIQUE (parent_instance_id, parent_field_ident, item_seq, active_marker),
    CONSTRAINT fk_run_instance_ident FOREIGN KEY (ident) REFERENCES run_ident (ident),
    CONSTRAINT fk_run_instance_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_instance_parent FOREIGN KEY (parent_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_instance_type_version FOREIGN KEY (type_version_id) REFERENCES type_version (id),
    CONSTRAINT fk_run_instance_voided_by FOREIGN KEY (voided_by_instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_instance_parent CHECK (
        (parent_instance_id IS NULL AND parent_field_ident IS NULL AND item_seq IS NULL AND node_kind = 'COMPOSITE')
        OR (parent_instance_id IS NOT NULL AND parent_field_ident IS NOT NULL AND (item_seq IS NULL OR item_seq >= 1))
    ),
    CONSTRAINT chk_run_instance_node_type CHECK (
        (node_kind = 'COMPOSITE' AND type_kind IS NOT NULL AND (
            (type_kind = 'STATIC_OR_BUILTIN' AND type_version_id IS NOT NULL AND dynamic_type_id IS NULL)
            OR (type_kind = 'DYNAMIC' AND type_version_id IS NULL AND dynamic_type_id IS NOT NULL)
        ))
        OR (node_kind = 'LIST_ITEM_LEAF' AND parent_instance_id IS NOT NULL AND item_seq IS NOT NULL AND item_seq >= 1
            AND type_kind IS NULL AND type_version_id IS NULL AND dynamic_type_id IS NULL)
    ),
    CONSTRAINT chk_run_instance_status CHECK (
        (status = 'PROCESSING' AND completed_at IS NULL)
        OR (status = 'COMPLETED' AND completed_at IS NOT NULL)
    ),
    CONSTRAINT chk_run_instance_voided CHECK (
        (voided = 0 AND active_marker IS NOT NULL AND active_marker = 1
            AND void_reason IS NULL AND voided_by_instance_id IS NULL AND voided_at IS NULL)
        OR (voided = 1 AND active_marker IS NULL
            AND void_reason IS NOT NULL AND voided_at IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='运行期实例与列表项节点(一、3，五、2，五、15，R1–R3，R6，G3，G4)';

CREATE TABLE run_instance_material (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    instance_id BIGINT NOT NULL COMMENT '所属复合实例(run_instance.id)',
    seq INT NOT NULL COMMENT '在本实例素材列表中的顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '指向素材文档(run_material_doc.id)',
    start_pos INT NULL COMMENT '起始字符码点序号(>=1)；整份文档时为空',
    end_pos INT NULL COMMENT '结束字符码点序号(>=start_pos)；整份文档时为空',
    source_kind VARCHAR(24) NOT NULL COMMENT '并入来源(五、2): INHERITED 上层传下(根实例为初始原始数据) | LOOKBACK 回查并入 | USER_SUPPLEMENT 用户补充',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_instance_material_seq UNIQUE (instance_id, seq),
    CONSTRAINT fk_run_instance_material_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_instance_material_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT chk_run_instance_material_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_instance_material_range CHECK (
        (start_pos IS NULL AND end_pos IS NULL)
        OR (start_pos IS NOT NULL AND end_pos IS NOT NULL AND start_pos >= 1 AND end_pos >= start_pos)
    ),
    CONSTRAINT chk_run_instance_material_source CHECK (
        source_kind IN ('INHERITED', 'LOOKBACK', 'USER_SUPPLEMENT')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实例关联的素材位置列表(一、3，五、2，R3)';

CREATE TABLE run_field_state (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    instance_id BIGINT NOT NULL COMMENT '所属复合实例(run_instance.id)',
    field_seq INT NOT NULL COMMENT '字段在所属类型定义中的S4处理顺序，从1开始',
    field_ident VARCHAR(64) NOT NULL COMMENT '字段标识符',
    status VARCHAR(24) NOT NULL COMMENT '字段状态(五、2，五、16): PENDING 待处理 | CONFIRMED 已确认 | AWAITING_GUIDE 待引导 | BLOCKED 受阻 | MISSING_TEMP 暂缺',
    blocked_by_problem_id BIGINT NULL COMMENT 'status=BLOCKED 时受阻于哪条交给设计的问题(4.4 建 run_problem 后加外键)',
    missing_provided_by VARCHAR(255) NULL COMMENT 'status=MISSING_TEMP 时由谁提供(五、16)',
    missing_provide_when VARCHAR(255) NULL COMMENT 'status=MISSING_TEMP 时何时提供(五、16)',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间(仅实例完成前或未结问题流转时可变，G4)',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_field_state_seq UNIQUE (instance_id, field_seq),
    CONSTRAINT uk_run_field_state_ident UNIQUE (instance_id, field_ident),
    CONSTRAINT fk_run_field_state_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_field_state_seq CHECK (field_seq >= 1),
    CONSTRAINT chk_run_field_state_status CHECK (
        (status IN ('PENDING', 'CONFIRMED', 'AWAITING_GUIDE')
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (status = 'BLOCKED'
            AND blocked_by_problem_id IS NOT NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (status = 'MISSING_TEMP'
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NOT NULL AND missing_provide_when IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实例字段级整体状态(五、2，五、16，G1，G4)：承接空可选字段、0项列表及受阻/待引导/暂缺';

CREATE TABLE run_field_value (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    field_state_id BIGINT NOT NULL COMMENT '所属实例字段(run_field_state.id)',
    item_seq INT NOT NULL COMMENT '提取结果序号，从1开始；非列表字段固定为1，列表字段为已落地项序号1..k',
    list_item_instance_id BIGINT NULL COMMENT '列表字段每项对应的全局唯一节点(run_instance.id)；非列表字段为空(R1)',
    value_kind VARCHAR(16) NOT NULL COMMENT '值的种类(五、2): LITERAL 字面量 | COMPOSITE 下层实例 | REF 引用 | DEF_DATA 类型定义数据(R6)',
    literal_value VARCHAR(4000) NULL COMMENT 'LITERAL 时的规范写法文本',
    child_instance_id BIGINT NULL COMMENT 'COMPOSITE 或 DEF_DATA 时指向的下层复合/定义数据实例(run_instance.id)',
    ref_instance_id BIGINT NULL COMMENT 'REF 时指向的被引用列表项节点(run_instance.id，R3)',
    source_kind VARCHAR(24) NOT NULL COMMENT '出处种类(五、2): ORIGINAL 原文 | LOOKBACK 原文(回查) | INFERENCE 推断 | DEFINITION 定义 | USER_SUPPLEMENT 用户补充',
    item_status VARCHAR(24) NOT NULL COMMENT '本条提取结果状态(五、2): PENDING 待处理 | CONFIRMED 已确认 | AWAITING_GUIDE 待引导 | BLOCKED 受阻 | MISSING_TEMP 暂缺',
    blocked_by_problem_id BIGINT NULL COMMENT 'item_status=BLOCKED 时关联的问题(4.4 建 run_problem 后加外键)',
    missing_provided_by VARCHAR(255) NULL COMMENT 'item_status=MISSING_TEMP 时由谁提供',
    missing_provide_when VARCHAR(255) NULL COMMENT 'item_status=MISSING_TEMP 时何时提供',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_field_value_seq UNIQUE (field_state_id, item_seq),
    CONSTRAINT uk_run_field_value_list_item UNIQUE (list_item_instance_id),
    CONSTRAINT uk_run_field_value_child UNIQUE (child_instance_id),
    CONSTRAINT fk_run_field_value_field_state FOREIGN KEY (field_state_id) REFERENCES run_field_state (id),
    CONSTRAINT fk_run_field_value_list_item FOREIGN KEY (list_item_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_field_value_child FOREIGN KEY (child_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_field_value_ref FOREIGN KEY (ref_instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_field_value_seq CHECK (item_seq >= 1),
    CONSTRAINT chk_run_field_value_payload CHECK (
        (value_kind = 'LITERAL' AND literal_value IS NOT NULL AND child_instance_id IS NULL AND ref_instance_id IS NULL)
        OR (value_kind = 'COMPOSITE' AND child_instance_id IS NOT NULL AND literal_value IS NULL AND ref_instance_id IS NULL
            AND (list_item_instance_id IS NULL OR list_item_instance_id = child_instance_id))
        OR (value_kind = 'REF' AND ref_instance_id IS NOT NULL AND literal_value IS NULL AND child_instance_id IS NULL
            AND source_kind <> 'DEFINITION'
            AND (list_item_instance_id IS NULL OR list_item_instance_id <> ref_instance_id))
        OR (value_kind = 'DEF_DATA' AND child_instance_id IS NOT NULL AND list_item_instance_id IS NULL
            AND literal_value IS NULL AND ref_instance_id IS NULL
            AND source_kind = 'DEFINITION')
    ),
    CONSTRAINT chk_run_field_value_source CHECK (
        source_kind IN ('ORIGINAL', 'LOOKBACK', 'INFERENCE', 'DEFINITION', 'USER_SUPPLEMENT')
    ),
    CONSTRAINT chk_run_field_value_status CHECK (
        (item_status IN ('PENDING', 'CONFIRMED', 'AWAITING_GUIDE')
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (item_status = 'BLOCKED'
            AND blocked_by_problem_id IS NOT NULL AND missing_provided_by IS NULL AND missing_provide_when IS NULL)
        OR (item_status = 'MISSING_TEMP'
            AND blocked_by_problem_id IS NULL AND missing_provided_by IS NOT NULL AND missing_provide_when IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段提取结果(五、2，R1–R3，R6)：每行一个值、出处与状态';

CREATE TABLE run_value_source (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    field_value_id BIGINT NOT NULL COMMENT '所属字段提取结果(run_field_value.id)',
    seq INT NOT NULL COMMENT '出处或依据条目顺序，从1开始',
    entry_kind VARCHAR(24) NOT NULL COMMENT '条目类别: MATERIAL 素材位置 | BASIS_POSITION 推断依据实例位置(一、3，R3)',
    material_doc_id BIGINT NULL COMMENT 'MATERIAL 时指向的素材文档(run_material_doc.id)',
    start_pos INT NULL COMMENT 'MATERIAL 片段起始字符码点序号(>=1)；整份文档为空',
    end_pos INT NULL COMMENT 'MATERIAL 片段结束字符码点序号(>=start_pos)；整份文档为空',
    basis_instance_id BIGINT NULL COMMENT 'BASIS_POSITION 时指向的依据实例或列表项节点(run_instance.id)',
    basis_field_ident VARCHAR(64) NULL COMMENT 'BASIS_POSITION 指向字段时的字段标识符；指向实例或列表项本身时为空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_value_source_seq UNIQUE (field_value_id, seq),
    CONSTRAINT fk_run_value_source_field_value FOREIGN KEY (field_value_id) REFERENCES run_field_value (id),
    CONSTRAINT fk_run_value_source_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT fk_run_value_source_basis_instance FOREIGN KEY (basis_instance_id) REFERENCES run_instance (id),
    CONSTRAINT chk_run_value_source_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_value_source_entry CHECK (
        (entry_kind = 'MATERIAL' AND material_doc_id IS NOT NULL
            AND basis_instance_id IS NULL AND basis_field_ident IS NULL
            AND ((start_pos IS NULL AND end_pos IS NULL)
                OR (start_pos IS NOT NULL AND end_pos IS NOT NULL AND start_pos >= 1 AND end_pos >= start_pos)))
        OR (entry_kind = 'BASIS_POSITION' AND basis_instance_id IS NOT NULL
            AND material_doc_id IS NULL AND start_pos IS NULL AND end_pos IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='字段提取结果的出处位置与推断依据(一、3，五、2，R3)';
```

- **数据库保证与程序保证分工（`4.2`）**：
  - 数据库保证：`run_instance.ident` 全局唯一且必先登记于 `run_ident`（`uk_run_instance_ident`、`fk_run_instance_ident`，落实 `R1`、`G3`）；同一活跃列表位置不重复（`uk_run_instance_active_list_item`）；根实例与子实例父链、节点类别、处理状态、作废标记组合合法（`chk_run_instance_*`）；同一实例内字段序号与字段名唯一（`uk_run_field_state_*`）；字段状态与 `blocked_by_problem_id`、`missing_provided_by`、`missing_provide_when` 严格互斥完备（`chk_run_field_state_status`、`chk_run_field_value_status`）；四种值载荷互斥、`REF` 禁配 `'DEFINITION'` 且 `DEF_DATA` 与 `'DEFINITION'` 绑定（`chk_run_field_value_payload`）；出处条目 `MATERIAL` 与 `BASIS_POSITION` 载荷互斥且全部关联目标存在（外键）。
  - 程序保证：首次建立根实例时 `ident == run_execution.ident`，旧根实例作废后再次建立根实例时从 `run_ident` 分配全新递增标识（`G3`）；同一执行同一时刻至多一个未作废根实例，同一父实例非列表字段同一时刻至多一个未作废子实例；`parent_instance_id <> id` 且 `voided_by_instance_id <> id`；`type_version_id` 指向 `FINAL` 静态复合类型或 7 个 `BUILTIN` 定义/部件复合类型；宿主实例属于 7 个 `R6` 内置定义/部件复合类型时，其字段（`LITERAL` / `COMPOSITE`）的出处必须为 `'DEFINITION'`（`"定义"`），而宿主实例为普通静态业务复合类型时，仅定义字段（`DEF_DATA`）出处为 `'DEFINITION'`，其余字段出处不得为 `'DEFINITION'`；已落地关联 `LIST_ITEM_LEAF` 或 `child_instance_id` 节点的字段禁止通过 `inst.put_field` 重写或清空（`五、4`、`R1`、`G3`）；`status = 'COMPLETED'` 或 `voided = 1` 的实例严禁任何字段值、状态、素材或下层子实例新增/修改（`G4`）；作废操作只置一次 `voided = 1`、不物理删行且永不复用标识（`R2`、`G3`）；引用目标必须指向同一执行（或上游绑定）内未作废的对应列表项（`G2`）；素材 `end_pos <= run_material_doc.char_count`；文字列宽超长（如 `void_reason > 255`、`missing_provided_by > 255`、`literal_value > 4000`）整单回滚报 `STORAGE_CONFLICT` 且零 `run_ident` 消耗。

3. **步骤 `4.4` 建表与补加外键：`run_problem`、`run_problem_material`、`run_problem_step`**

```sql
CREATE TABLE run_problem (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    problem_no INT NOT NULL COMMENT '本执行内递增问题序号，从1开始(对应标识 p1, p2...)',
    kind VARCHAR(32) NOT NULL COMMENT '问题种类(五、11 全部14种之一)',
    position_kind VARCHAR(16) NOT NULL COMMENT '位置类别(一、3，五、11): INSTANCE 填写期实例位置 | DEF 链接期定义位置',
    instance_id BIGINT NULL COMMENT 'INSTANCE 时指向的实例或已落地列表项节点(run_instance.id)',
    field_ident VARCHAR(64) NULL COMMENT 'INSTANCE 指向具体字段(含未落地列项列表字段)时的字段标识符',
    def_position_text VARCHAR(512) NULL COMMENT 'DEF 时链接问题的定义位置原文',
    found_at_kind VARCHAR(16) NOT NULL COMMENT '发现于类别(五、11): CHECK 校验定义位置 | VERIFICATION 核验或阶段规则',
    found_at_text VARCHAR(512) NOT NULL COMMENT '发现于的校验定义位置原文或核验/规则名称',
    found_check_text VARCHAR(2000) NULL COMMENT '发现于动态类型(dyn/...)校验时必记的当时校验原文(一、3)；其余为空',
    judgment_kind VARCHAR(24) NOT NULL COMMENT '判断来源(五、11): SYSTEM_EXPR 系统表达式计算 | AI_OR_MECHANICAL AI判断或机械检查',
    expr_text VARCHAR(2000) NULL COMMENT 'SYSTEM_EXPR 时的表达式原文',
    expr_result VARCHAR(24) NULL COMMENT 'SYSTEM_EXPR 时的计算结果: 不成立 | 不清楚 | 因空不成立 | 类型不相容',
    conclusion VARCHAR(128) NULL COMMENT 'AI_OR_MECHANICAL 时的判断结论',
    reason VARCHAR(2000) NULL COMMENT 'AI_OR_MECHANICAL 时的判断理由说明',
    cause_problem_id BIGINT NULL COMMENT '起因问题(run_problem.id，如由定义失败转为缺失或矛盾，五、11)',
    hand_to VARCHAR(16) NULL COMMENT '交出去向(五、11): USER 用户 | DESIGN 设计 | UPSTREAM 前一环节；未交出或自动解决为空',
    outcome VARCHAR(32) NULL COMMENT '问题结局(五、11): RESOLVED_AUTO | RESOLVED_USER | MISSING_TEMP | CONVERTED | HANDED_TO_DESIGN | EXECUTION_NOT_STARTED；未结为空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    resolved_at DATETIME NULL COMMENT '得出终局结局的时间，仅 outcome 非空时非空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_problem_no UNIQUE (execution_id, problem_no),
    CONSTRAINT fk_run_problem_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_problem_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_problem_cause FOREIGN KEY (cause_problem_id) REFERENCES run_problem (id),
    CONSTRAINT chk_run_problem_no CHECK (problem_no >= 1),
    CONSTRAINT chk_run_problem_kind CHECK (
        kind IN (
            'MISSING', 'SOURCE_INVALID', 'UNCLEAR', 'CONTRADICTION', 'OMISSION', 'INCOMPLETE_LIST',
            'DEFINITION_FAILED', 'DUPLICATE', 'NON_CONVERGENT', 'UNASSIGNED', 'UNDER_DISPATCHED',
            'VERSION_UNAVAILABLE', 'VERSION_CONFLICT', 'INPUT_MISMATCH'
        )
    ),
    CONSTRAINT chk_run_problem_position CHECK (
        (position_kind = 'INSTANCE' AND instance_id IS NOT NULL AND def_position_text IS NULL
            AND kind NOT IN ('VERSION_UNAVAILABLE', 'VERSION_CONFLICT', 'INPUT_MISMATCH'))
        OR (position_kind = 'DEF' AND def_position_text IS NOT NULL AND instance_id IS NULL AND field_ident IS NULL
            AND kind IN ('VERSION_UNAVAILABLE', 'VERSION_CONFLICT', 'INPUT_MISMATCH'))
    ),
    CONSTRAINT chk_run_problem_found_at CHECK (
        (found_at_kind = 'CHECK' AND (
            (found_at_text LIKE 'dyn/%' AND found_check_text IS NOT NULL)
            OR (found_at_text LIKE 'def/%' AND found_check_text IS NULL)
        ))
        OR (found_at_kind = 'VERIFICATION' AND found_check_text IS NULL)
    ),
    CONSTRAINT chk_run_problem_judgment CHECK (
        (judgment_kind = 'SYSTEM_EXPR' AND expr_text IS NOT NULL AND expr_result IS NOT NULL
            AND expr_result IN ('不成立', '不清楚', '因空不成立', '类型不相容')
            AND conclusion IS NULL AND reason IS NULL)
        OR (judgment_kind = 'AI_OR_MECHANICAL' AND conclusion IS NOT NULL AND reason IS NOT NULL
            AND expr_text IS NULL AND expr_result IS NULL)
    ),
    CONSTRAINT chk_run_problem_lifecycle CHECK (
        (outcome IS NULL AND resolved_at IS NULL AND (hand_to IS NULL OR hand_to = 'USER'))
        OR (outcome IS NOT NULL AND resolved_at IS NOT NULL AND (
            (outcome IN ('RESOLVED_AUTO', 'CONVERTED') AND hand_to IS NULL)
            OR (outcome IN ('RESOLVED_USER', 'MISSING_TEMP') AND hand_to IS NOT NULL AND hand_to = 'USER')
            OR (outcome = 'HANDED_TO_DESIGN' AND hand_to IS NOT NULL AND hand_to = 'DESIGN')
            OR (outcome = 'EXECUTION_NOT_STARTED' AND hand_to IS NOT NULL AND hand_to IN ('DESIGN', 'UPSTREAM'))
        ))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='执行问题记录(一、3，五、11，R3，R7)：只增不删，完整记录全部已解决与未解决问题';

CREATE TABLE run_problem_material (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    problem_id BIGINT NOT NULL COMMENT '所属问题(run_problem.id)',
    role VARCHAR(24) NOT NULL COMMENT '用途: CANDIDATE_SOURCE 列项候选项出处 | JUDGMENT_EVIDENCE 判断依据片段',
    seq INT NOT NULL COMMENT '同用途内的顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '指向素材文档(run_material_doc.id)',
    start_pos INT NULL COMMENT '片段起始字符码点序号(>=1)；整份文档为空',
    end_pos INT NULL COMMENT '片段结束字符码点序号(>=start_pos)；整份文档为空',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_problem_material_seq UNIQUE (problem_id, role, seq),
    CONSTRAINT fk_run_problem_material_problem FOREIGN KEY (problem_id) REFERENCES run_problem (id),
    CONSTRAINT fk_run_problem_material_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT chk_run_problem_material_role CHECK (role IN ('CANDIDATE_SOURCE', 'JUDGMENT_EVIDENCE')),
    CONSTRAINT chk_run_problem_material_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_problem_material_range CHECK (
        (start_pos IS NULL AND end_pos IS NULL)
        OR (start_pos IS NOT NULL AND end_pos IS NOT NULL AND start_pos >= 1 AND end_pos >= start_pos)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问题记录关联的列项候选项出处与判断依据素材位置(一、3，五、11，R3)';

CREATE TABLE run_problem_step (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    problem_id BIGINT NOT NULL COMMENT '所属问题(run_problem.id)',
    step_no INT NOT NULL COMMENT '处理步骤顺序，从1开始',
    action VARCHAR(64) NOT NULL COMMENT '处理动作',
    result VARCHAR(2000) NOT NULL COMMENT '该步处理结果说明(含排查原因的结论)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_problem_step_no UNIQUE (problem_id, step_no),
    CONSTRAINT fk_run_problem_step_problem FOREIGN KEY (problem_id) REFERENCES run_problem (id),
    CONSTRAINT chk_run_problem_step_no CHECK (step_no >= 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问题的处理经过步骤(五、11，R7)：只增不删';

ALTER TABLE run_field_state
    ADD CONSTRAINT fk_run_field_state_blocked_problem
    FOREIGN KEY (blocked_by_problem_id) REFERENCES run_problem (id);

ALTER TABLE run_field_value
    ADD CONSTRAINT fk_run_field_value_blocked_problem
    FOREIGN KEY (blocked_by_problem_id) REFERENCES run_problem (id);
```

- **数据库保证与程序保证分工（`4.4`）**：
  - 数据库保证：14 种问题枚举白名单（`chk_run_problem_kind`）；链接期问题只用定义位置、填写期问题只用实例外键（`chk_run_problem_position`）；动态类型 `dyn/` 校验必带 `found_check_text`（`chk_run_problem_found_at`）；系统表达式判断与 AI/机械判断字段严格互斥（`chk_run_problem_judgment`）；`hand_to`、`outcome`、`resolved_at` 生命周期组合合法（`chk_run_problem_lifecycle`）；字段 `BLOCKED` 状态受外键保护必指向真实 `run_problem` 行（`fk_run_field_state_blocked_problem`、`fk_run_field_value_blocked_problem`）。
  - 程序保证：`problem_no` 在执行内从 `1` 连续递增（格式化为 `p1`、`p2`……）；`cause_problem_id <> id` 且属于同一 `execution_id`；`def_position_text` 与 `CHECK` 分支的 `found_at_text` 符合 `lex.def_position`（且 `CHECK` 分支必指向 `#类型校验n` 或 `#字段/字段校验n`，静态类型必带 `@版本`）；`VERIFICATION` 分支的 `found_at_text` 属于 14 项核验白名单；`SYSTEM_EXPR` 的 `expr_text` 符合 `syntax.expression`；交出方向 `hand_to` 与问题表配置的去向一致；已得出 `outcome` 的问题不可再追加步骤或二次完结；联动更新 `run_field_state` 与 `run_field_value` 时保持两表状态同步一致、严格遵守 `G4`（目标实例为 `COMPLETED` 或 `voided = 1` 时拒绝）且 `"未归属"`、`"派发不足"` 不阻塞任何字段；列宽超长整单回滚报 `STORAGE_CONFLICT`。

4. **步骤 `4.5` 建表与扩展：`ai_cache` 及 `ai_call_log` 新增列**

```sql
CREATE TABLE ai_cache (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    fingerprint CHAR(64) NOT NULL COMMENT 'SHA-256十六进制小写指纹(调用种类+提示词版本+模型实例+去实例标识规范化固定输入)',
    call_kind VARCHAR(32) NOT NULL COMMENT 'AI调用种类(六)',
    prompt_version VARCHAR(32) NOT NULL COMMENT '提示词模板版本',
    model_instance VARCHAR(64) NOT NULL COMMENT '模型调用实例标识(ai_model_instance.instance_key 或 fake-default)',
    canonical_input_json LONGTEXT NOT NULL COMMENT '剥离实例标识后的规范化固定输入JSON(六)',
    response_json LONGTEXT NOT NULL COMMENT '通过严格格式校验的规范化JSON输出(六)',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次缓存时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_ai_cache_fingerprint UNIQUE (fingerprint)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI调用结果缓存(六，计划4.5)：仅存储格式校验通过的输出，只增不改';

ALTER TABLE ai_call_log ADD COLUMN call_kind VARCHAR(32) NULL COMMENT 'AI调用种类(六)；直调调试为空';
ALTER TABLE ai_call_log ADD COLUMN prompt_version VARCHAR(32) NULL COMMENT '提示词模板版本；直调调试为空';
ALTER TABLE ai_call_log ADD COLUMN fingerprint CHAR(64) NULL COMMENT '固定输入SHA-256缓存指纹；直调调试为空';
ALTER TABLE ai_call_log ADD COLUMN cache_hit TINYINT NOT NULL DEFAULT 0 COMMENT '是否命中缓存(六): 1命中, 0未命中';
ALTER TABLE ai_call_log ADD COLUMN execution_id BIGINT NULL COMMENT '关联执行(run_execution.id)；无关联执行或直调为空';
ALTER TABLE ai_call_log ADD COLUMN instance_position VARCHAR(512) NULL COMMENT '调用关联的实例位置(一、3)；无关联位置或直调为空';
ALTER TABLE ai_call_log ADD CONSTRAINT fk_ai_call_log_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id);
ALTER TABLE ai_call_log ADD CONSTRAINT chk_ai_call_log_framework CHECK (
    (call_kind IS NULL AND prompt_version IS NULL AND fingerprint IS NULL AND cache_hit = 0 AND execution_id IS NULL AND instance_position IS NULL)
    OR (call_kind IS NOT NULL AND prompt_version IS NOT NULL AND fingerprint IS NOT NULL AND cache_hit IN (0, 1))
);
CREATE INDEX idx_ai_call_log_fingerprint ON ai_call_log (fingerprint);
CREATE INDEX idx_ai_call_log_execution_id ON ai_call_log (execution_id);
```

- **数据库保证与程序保证分工（`4.5`）**：
  - 数据库保证：`ai_cache.fingerprint` 全局唯一（`uk_ai_cache_fingerprint`）；框架调用日志必须同时写入 `call_kind`、`prompt_version`、`fingerprint` 且 `cache_hit IN (0, 1)`，而直调日志保持原行为（`chk_ai_call_log_framework`）；`execution_id` 非空时受 `fk_ai_call_log_execution` 保护。
  - 程序保证：仅在模型回复通过严格 JSON 解析与该调用种类固定输出格式白名单校验后才写入 `ai_cache`；调用异常、假 AI 无匹配或输出格式不合格时绝不写入 `ai_cache`，但必写一条 `status = 'FAILED'`、`cache_hit = 0` 的 `ai_call_log` 失败留痕；命中缓存时不调用模型/不消费假 AI 脚本，并必写一条 `status = 'SUCCESS'`、`cache_hit = 1` 的 `ai_call_log` 复用留痕（`R7`、规范六第 4、6 条）。

#### （三）全部 `23` 个能力、`222` 项 `(capability, error_code)` 映射与第 `0`–`3` 层检查顺序

1. **通用第 `0`–`3` 层检查顺序**（所有 `23` 个能力统一遵循，每层全量通过才进入下一层）：
   - **第 `0` 层：顶层 `input` 类型与前置 `state` 装入**：
     - 若顶层 `input` 不是 JSON 对象（如 `null`、`[]`、字符串、数值、布尔），不抛 `CaseStateError`，有状态能力直接挂空前后状态快照，一律返回 `{"error": "FORMAT_STRUCTURE_INVALID"}`；
     - 无状态能力（`eval.expression`、`prob.table_config`、`ai.validate_script`）不接受 `"state"` 键（若携带 `"state"` 键，进入第 `1` 层报 `FORMAT_KEY_UNKNOWN`）；
     - 有状态能力（其余 `20` 个能力）若携带 `"state"` 键，先按该能力所属步骤的前置状态规则校验并落库（不合规抛 `CaseStateError`），除去 `"state"` 后的字典记为 `body`。
   - **第 `1` 层：顶层空对象、空容器/空值与键集合检查**：
     - 第 `1` 层仅检查 `body` 顶层对象及其直接属性值：有必填键的能力（除 `prob.table_config` 外共 `22` 个能力）若顶层 `input` 为 `{}`，或 `body` 的直接属性值含 `null`、`{}`、不允许为空的 `[]` → `FORMAT_STRUCTURE_INVALID`（注：`prob.table_config` 无必填键，允许 `{}`；直接属性或子结构中明确声明允许 `[]` 的语义空数组——如 `inst.put_field` 表示 `0` 项列表的 `"items": []`、`inst.put_field` 推断出处的 `"basis_positions": []`、`eval.expression` 绑定内表示空列表的 `"items": []`、`ai.validate_script` / `fake_ai` 的 `"steps": []`、`ai.call` 固定输入中的 `"params": []` 与 `"prior_fields": []`——按各白名单放行，`inst.create_child` 可选空素材采用省略键方式；嵌套子对象内部的 `null`/`{}`/`[]` 不在第 `1` 层递归拦截，统一交由第 `2` 层各子结构校验器处理——其中 `ai.call` / `ai.call_sequence` 内 `fake_ai` 的内部结构［含内部 `null`］交由第 `2` 层第 ⑥ 步 `ai.validate_script` 检查并统一映射为 `FAKE_AI_SCRIPT_INVALID`，`fake_ai.steps[*].reply_json` 仅要求其自身不为 `null`，其取值本身或内部嵌套的 `{}`、`[]`、`null` 均作为模拟模型原始 JSON 回复放行进入调用期输出格式校验）；
     - `body` 含未声明的多余键 → `FORMAT_KEY_UNKNOWN`；
     - `body` 缺少必填键（或互斥必选键未给出） → `FORMAT_KEY_MISSING`；条件键互斥冲突（如 `ai.validate_script` 同时传 `script` 与 `text`） → `FORMAT_STRUCTURE_INVALID`。
   - **第 `2` 层：参数词法、句法与标量取值检查**（按固定字段顺序逐项核对，如 `execution_id` → `EXECUTION_ID_INVALID`，`instance_id` → `INSTANCE_ID_INVALID`，`problem_id` → `PROBLEM_ID_INVALID`，标识符 → `IDENTIFIER_INVALID`，位置 → `MATERIAL_POSITION_INVALID` / `INSTANCE_POSITION_INVALID` / `DEF_POSITION_INVALID`，类型名 → `TYPE_INVALID`，表达式 → `EXPRESSION_INVALID`，其余标量枚举/结构 → 对应专用码或 `FORMAT_VALUE_INVALID`）。
   - **第 `3` 层：数据库状态、业务规则、不可变护栏（`R4`、`G3`、`G4`）与存储列宽约束（`STORAGE_CONFLICT`）**。

2. **全部 `23` 个能力总表**：

| 能力名 | 步骤 / 用例组 | 输入（除有状态能力可选 `"state"` 外） | `ok` 输出固定键序（`?` 为条件键，无值省略） | 错误码集合（共 `222` 项） |
|---|---|---|---|---|
| `src.register_doc` | `4.1` / `TC-SRC` | `{"execution_id": "r01", "source": "原始数据"\|"用户补充", "content": 正文, "replaces_doc"?: "src/dK"}` | `{"doc": {"doc": "src/d1", "doc_no": 1, "execution_id": "r01", "source": …, "char_count": N, "replaces_doc"?: "src/dK", "content": …}}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`MATERIAL_CONTENT_EMPTY`、`EXECUTION_NOT_FOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_REPLACE_INVALID`（`10`） |
| `src.read_doc` | `4.1` / `TC-SRC` | `{"execution_id": "r01", "position": "src/dN" 或 "src/dN/起~止"}` | 整份：`{"doc": "src/dN", "position": "src/dN", "source": …, "char_count": N, "replaces_doc"?: …, "replaced_by"?: …, "text": 全文}`；切片：`{"doc": "src/dN", "position": "src/dN/起~止", "source": …, "char_count": N, "start": 起, "end": 止, "slice_length": 止-起+1, "replaces_doc"?: …, "replaced_by"?: …, "text": 切片}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`EXECUTION_NOT_FOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`（`8`） |
| `src.list_docs` | `4.1` / `TC-SRC` | `{"execution_id": "r01"}` | `{"execution_id": "r01", "docs": [{"doc": "src/d1", "doc_no": 1, "source": …, "char_count": N, "replaces_doc"?: …, "replaced_by"?: …}, …]}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`EXECUTION_NOT_FOUND`（`5`） |
| `src.update_doc` | `4.1` / `TC-SRC` | `{"execution_id": "r01", "doc": "src/dN", "content": 新正文}` | —（已登记文档一律不可改，`R4`） | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`MATERIAL_CONTENT_EMPTY`、`EXECUTION_NOT_FOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_DOC_IMMUTABLE`（`9`） |
| `src.delete_doc` | `4.1` / `TC-SRC` | `{"execution_id": "r01", "doc": "src/dN"}` | —（已登记文档一律不可删，`R4`、`R7`） | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`EXECUTION_NOT_FOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_DOC_IMMUTABLE`（`8`） |
| `inst.create_root` | `4.2` / `TC-INST` | `{"execution_id": "r01", "materials": ["src/d1", …]}` | `{"instance": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`FORMAT_VALUE_INVALID`、`EXECUTION_NOT_FOUND`、`ROOT_INSTANCE_ALREADY_EXISTS`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`（`10`） |
| `inst.create_child` | `4.2` / `TC-INST` | `{"parent_instance_id": "r01", "field": 字段名, "item_seq"?: 正整数, "type": 类型名, "materials"?: [素材位置…]}` | `{"instance": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`IDENTIFIER_INVALID`、`TYPE_INVALID`、`MATERIAL_POSITION_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`FIELD_NOT_DECLARED`、`VERSION_NOT_FOUND`、`FIELD_KIND_MISMATCH`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`STORAGE_CONFLICT`（`16`） |
| `inst.append_material` | `4.2` / `TC-INST` | `{"instance_id": "r01", "position": 素材位置, "source": "回查并入"\|"用户补充"}` | `{"instance": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`（`10`） |
| `inst.put_field` | `4.2` / `TC-INST` | `{"instance_id": "r01", "field": 字段名, "status": 字段状态, "provided_by"?: …, "provide_when"?: …, "result"?: <单值结果>, "items"?: [<列表项结果>…]}` | `{"instance": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`IDENTIFIER_INVALID`、`MATERIAL_POSITION_INVALID`、`INSTANCE_POSITION_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`FIELD_NOT_DECLARED`、`FIELD_VALUE_INVALID`、`REFERENCE_TARGET_INVALID`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`STORAGE_CONFLICT`（`16`） |
| `inst.complete` | `4.2` / `TC-INST` | `{"instance_id": "r01"}` | `{"instance": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`INSTANCE_ID_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`（`6`） |
| `inst.void_subtree` | `4.2` / `TC-INST` | `{"instance_id": "r01", "reason": 作废原因, "voided_by"?: 新起点实例标识}` | `{"voided_ids": ["r01", …]（本次新置作废的全部 COMPOSITE 与 LIST_ITEM_LEAF 标识，按 run_instance.id ASC）, "root_voided": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_ALREADY_VOIDED`、`STORAGE_CONFLICT`（`8`） |
| `inst.get` | `4.2` / `TC-INST` | `{"instance_id": "r01"}` | `{"instance": <InstanceSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`INSTANCE_ID_INVALID`、`INSTANCE_NOT_FOUND`（`5`） |
| `eval.expression` | `4.3` / `TC-EVAL` | `{"expression": 表达式原文, "types"?: [定稿类型…], "dynamic_types"?: {…}, "self_field"?: 列表每项字段名, "bindings"?: {…}}` | `{"result": "成立"\|"不成立"\|"不清楚"\|"因空不成立", "passed": true\|false}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXPRESSION_INVALID`、`EVAL_BINDING_INVALID`、`EVAL_NAME_UNRESOLVED`、`EVAL_TYPE_INVALID`、`EVAL_PENDING_TYPE_INCOMPATIBLE`（`9`） |
| `prob.table_config` | `4.4` / `TC-PROB` | `{}` 或 `{"kind": 问题种类}` | 全表：`{"entries": [<ProblemConfig>×14]}`；单项：`{"entry": <ProblemConfig>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`PROBLEM_KIND_UNKNOWN`（`3`） |
| `prob.record` | `4.4` / `TC-PROB` | `{"execution_id": "r01", "kind": 种类, "position": 位置字符串, "candidate_sources"?: [素材位置…], "found_at": {…}, "judgment": {…}, "cause_problem_id"?: "p1"}` | `{"problem": <ProblemSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`PROBLEM_KIND_UNKNOWN`、`INSTANCE_POSITION_INVALID`、`DEF_POSITION_INVALID`、`MATERIAL_POSITION_INVALID`、`EXPRESSION_INVALID`、`PROBLEM_ID_INVALID`、`EXECUTION_NOT_FOUND`、`INSTANCE_NOT_FOUND`、`FIELD_NOT_DECLARED`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`PROBLEM_NOT_FOUND`、`STORAGE_CONFLICT`（`18`） |
| `prob.append_step` | `4.4` / `TC-PROB` | `{"execution_id": "r01", "problem_id": "p1", "action": 动作, "result": 结果说明}` | `{"problem": <ProblemSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`PROBLEM_ID_INVALID`、`EXECUTION_NOT_FOUND`、`PROBLEM_NOT_FOUND`、`PROBLEM_ALREADY_RESOLVED`、`STORAGE_CONFLICT`（`10`） |
| `prob.resolve` | `4.4` / `TC-PROB` | `{"execution_id": "r01", "problem_id": "p1", "action": "交给用户"\|"交给设计"\|"自动解决"\|"用户补充解决"\|"记为暂缺"\|"转为其他问题", "involved_fields"?: [字段实例位置…], "provided_by"?: …, "provide_when"?: …}` | `{"problem": <ProblemSnapshot>, "updated_fields": [<FieldStateSummary>…]}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`PROBLEM_ID_INVALID`、`INSTANCE_POSITION_INVALID`、`EXECUTION_NOT_FOUND`、`PROBLEM_NOT_FOUND`、`PROBLEM_ALREADY_RESOLVED`、`PROBLEM_TRANSITION_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`FIELD_NOT_DECLARED`、`STORAGE_CONFLICT`（`15`） |
| `prob.get` | `4.4` / `TC-PROB` | `{"execution_id": "r01", "problem_id": "p1"}` | `{"problem": <ProblemSnapshot>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`PROBLEM_ID_INVALID`、`EXECUTION_NOT_FOUND`、`PROBLEM_NOT_FOUND`（`7`） |
| `prob.list` | `4.4` / `TC-PROB` | `{"execution_id": "r01"}` | `{"execution_id": "r01", "problems": [<ProblemSnapshot>…]}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`EXECUTION_NOT_FOUND`（`5`） |
| `ai.validate_script` | `4.5` / `TC-AI` | `{"script": 脚本对象}` 或 `{"text": 脚本JSON原文}` | `{"format": "baton-fake-ai/1", "step_count": K, "total_slots": M, "steps": [<规范化步骤>…]}` | `FORMAT_UNSUPPORTED`、`FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`（`5`） |
| `ai.call` | `4.5` / `TC-AI` | `{"call_kind": "抽取", "model_instance"?: …, "prompt_version"?: …, "execution_id"?: "r01", "instance_position"?: …, "input": <固定输入>, "fake_ai": <脚本>}` | `{"call_kind": …, "model_instance": …, "prompt_version": …, "fingerprint": "<64位hex>", "cache_hit": bool, "output": <规范化输出>}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`INSTANCE_POSITION_INVALID`、`AI_CALL_KIND_UNSUPPORTED`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`（`14`） |
| `ai.call_sequence` | `4.5` / `TC-AI` | `{"fake_ai": <脚本>, "calls": [{"call_kind": …, "model_instance"?: …, "prompt_version"?: …, "execution_id"?: …, "instance_position"?: …, "input": …}, …]}` | `{"results": [{"call_kind": …, "model_instance": …, "prompt_version": …, "fingerprint": …, "cache_hit": bool, "output": …}, …]}` | 同 `ai.call`（`14`；按顺序逐笔执行，某笔在调用期报 `FAKE_AI_NO_MATCH` / `AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID` 时，此前已完成调用的缓存与留痕以及本笔失败留痕均如实持久化在 `after` 状态中并立即中止返回该错误码） |
| `src.locate_quote` | `4.6` / `TC-SRC-LOC` | `{"execution_id": "r01", "scope": ["src/d1", "src/d2/1~30", …], "quote": 原文引文}` | `{"position": "src/dN/起~止", "doc": "src/dN", "start": 起, "end": 止, "quote": 原文引文}` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`QUOTE_INVALID`、`EXECUTION_NOT_FOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`QUOTE_NOT_FOUND`、`QUOTE_AMBIGUOUS`（`11`） |

3. **各能力在第 `1`–`3` 层的同层参数检查先后顺序明细**（同层多错并存时按下列固定顺序逐项检查，在首处错误立即返回）：
   - **`src.*`（`4.1` 与 `4.6`）**：
     - `src.register_doc`：第 `2` 层 ① `execution_id`（非字符串或不匹配 `^[a-z][a-z0-9]*$` → `EXECUTION_ID_INVALID`）→ ② `source`（非字符串或不在 `{"原始数据", "用户补充"}` 中 → `FORMAT_VALUE_INVALID`）→ ③ `replaces_doc`（若给出：非字符串、`lex.material_position` 失败或带 `起~止` 片段 → `MATERIAL_POSITION_INVALID`）→ ④ `content`（非字符串、空串 `""`、无任何非空白字符、含 `\u0000` 或 Unicode 码点数 `> 2147483647` → `MATERIAL_CONTENT_EMPTY`）；第 `3` 层 ① 执行在 `run_execution` 中不存在 → `EXECUTION_NOT_FOUND` → ② 若给出了 `replaces_doc`：本次 `source == "用户补充"` → `MATERIAL_REPLACE_INVALID`；`replaces_doc` 在本执行不存在 → `MATERIAL_DOC_NOT_FOUND`；目标文档自身 `source != "原始数据"` 或已被本执行另一文档替换过 → `MATERIAL_REPLACE_INVALID`。
     - `src.read_doc`：第 `2` 层 ① `execution_id` → `EXECUTION_ID_INVALID` → ② `position`（非字符串或 `lex.material_position` 失败 → `MATERIAL_POSITION_INVALID`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② 文档号在本执行不存在 → `MATERIAL_DOC_NOT_FOUND` → ③ 带 `start~end` 且 `end > char_count` → `MATERIAL_RANGE_OUT_OF_BOUNDS`。
     - `src.list_docs`：第 `2` 层 `execution_id` → `EXECUTION_ID_INVALID`；第 `3` 层 `EXECUTION_NOT_FOUND`。
     - `src.update_doc` / `src.delete_doc`：第 `2` 层 ① `execution_id` → `EXECUTION_ID_INVALID` → ② `doc`（非字符串、`lex.material_position` 失败或带 `起~止` 片段 → `MATERIAL_POSITION_INVALID`）→ ③（仅 `update_doc`）`content`（非字符串、空串、纯空白、含 `\u0000` 或码点数 `> 2147483647` → `MATERIAL_CONTENT_EMPTY`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② `doc` 在本执行不存在 → `MATERIAL_DOC_NOT_FOUND` → ③ 已登记文档拒绝改删 → `MATERIAL_DOC_IMMUTABLE`。
     - `src.locate_quote`：第 `1` 层 `"scope": []` 报 `FORMAT_STRUCTURE_INVALID`（`"quote": ""` 为非 `null` 字符串，进入第 `2` 层检查）；第 `2` 层 ① `execution_id` → `EXECUTION_ID_INVALID` → ② `scope`（非数组报 `FORMAT_STRUCTURE_INVALID`；按 `scope[0..m-1]` 下标顺序逐项查非字符串或 `lex.material_position` 失败 → `MATERIAL_POSITION_INVALID`）→ ③ `quote`（非字符串、空串 `""` 或含 `\u0000` → `QUOTE_INVALID`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② 按 `scope[0..m-1]` 下标顺序逐项核对素材存在性与边界（文档在本执行不存在 → `MATERIAL_DOC_NOT_FOUND`；片段 `end > char_count` → `MATERIAL_RANGE_OUT_OF_BOUNDS`）→ ③ 全量 `scope` 校验通过后扫描引文并按绝对位置去重（`0` 处 → `QUOTE_NOT_FOUND`；`>= 2` 处 → `QUOTE_AMBIGUOUS`）。
   - **`inst.*`（`4.2`）**：
     - `inst.create_root`：第 `2` 层 ① `execution_id`（`EXECUTION_ID_INVALID`）→ ② `materials`（非数组报 `FORMAT_VALUE_INVALID`，元素按序查 `MATERIAL_POSITION_INVALID`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② 本执行已有活跃根实例 `ROOT_INSTANCE_ALREADY_EXISTS` → ③ 按 `materials` 顺序查 `MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`。
     - `inst.create_child`：第 `2` 层 ① `parent_instance_id`（`INSTANCE_ID_INVALID`）→ ② `field`（`IDENTIFIER_INVALID`）→ ③ `item_seq`（若给出：非正整数或布尔或 `> 2147483647` → `FORMAT_VALUE_INVALID`）→ ④ `type`（`lex.type` 失败或写动态 `{…}` / 不带版本静态类型 → `TYPE_INVALID`）→ ⑤ `materials`（若给出：非数组报 `FORMAT_VALUE_INVALID`，元素按序查 `MATERIAL_POSITION_INVALID`）；第 `3` 层 ① 父复合实例不存在 → `INSTANCE_NOT_FOUND` → ② 父实例已完成或已作废 → `INSTANCE_IMMUTABLE` → ③ `field` 未在父实例类型声明 → `FIELD_NOT_DECLARED` → ④ 先核对传入 `type` 在类型库中是否存在（带版本静态类型在库中无该 `FINAL` 版本，或 `def/core/…` 不在内置类型中 → `VERSION_NOT_FOUND`）→ ⑤ 再核对父字段为复合/定义类别、`item_seq` 有无与字段是否列表一致、`type` 非内置值类型（及非 `def/core/type_ref`）且与字段声明类型一致（含字段声明为 `{path}` 时无法匹配 → `FIELD_KIND_MISMATCH`）→ ⑥ 按 `materials` 顺序查本执行 `MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS` → ⑦ 父实例该字段（或该 `item_seq`）已有未作废子实例或分配 `ident` 超长 → `STORAGE_CONFLICT`。
     - `inst.append_material`：第 `2` 层 ① `instance_id`（`INSTANCE_ID_INVALID`）→ ② `position`（`MATERIAL_POSITION_INVALID`）→ ③ `source`（非 `"回查并入"` / `"用户补充"` → `FORMAT_VALUE_INVALID`）；第 `3` 层 ① `INSTANCE_NOT_FOUND` → ② `INSTANCE_IMMUTABLE` → ③ 本执行 `MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`。
     - `inst.put_field`：第 `2` 层 ① `instance_id`（`INSTANCE_ID_INVALID`）→ ② `field`（`IDENTIFIER_INVALID`）→ ③ `status`（不在 `{"待处理", "已确认", "待引导", "暂缺"}` 中，或 `"暂缺"` 未同时给合法普通文本 `provided_by` 与 `provide_when`，或非 `"暂缺"` 给了 `provided_by`/`provide_when`，或同时给了 `result` 与 `items`，或 `"待处理"` 携带了 `result` / 非空 `items` → `FORMAT_VALUE_INVALID`）→ ④ `result` / `items[*]` 子对象结构（非对象/含 `null`/空对象或载荷条件键与 `value_kind`、`source.kind` 不符报 `FORMAT_STRUCTURE_INVALID`）、允许键白名单（误传 `item_id`/`item_position`/`ref_position`/`blocked_by_problem`/`item_seq` 等未允许键报 `FORMAT_KEY_UNKNOWN`，缺 `value_kind`/`source`/`status` 或 `source.kind`/`source.materials` 报 `FORMAT_KEY_MISSING`）、内嵌 `child_instance_id` / `ref_target_id`（`INSTANCE_ID_INVALID`）、`source.basis_positions[*]`（`INSTANCE_POSITION_INVALID`）、`source.materials[*]`（`MATERIAL_POSITION_INVALID`）、以及结果级 `status`（仅取 `{"已确认", "待引导", "暂缺"}`）与 `provided_by`/`provide_when` 配对及字段级 `status` 与 `result.status` / 非空 `items[*].status` 聚合状态一致性（`FORMAT_VALUE_INVALID`）；第 `3` 层 ① `INSTANCE_NOT_FOUND` → ② `INSTANCE_IMMUTABLE` → ③ `FIELD_NOT_DECLARED` → ④ 字段已有落地 `run_instance` 节点禁止重写、字段数量与 `result`/`items` 形态不符（含 `"必填"` 字段无 `result` 却置 `"已确认"`）、值种类/字面量规范写法/`{base}`/`{path}`/子实例归属/出处种类与宿主类型配对不符 → `FIELD_VALUE_INVALID` → ⑤ 引用目标不存在/已作废/跨执行/非目标列表项 → `REFERENCE_TARGET_INVALID` → ⑥ 出处素材或推断依据位置在本执行不存在/越界（`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`；推断依据实例/字段不存在报 `FIELD_VALUE_INVALID`）→ ⑦ 列宽超限（`provided_by`/`provide_when > 255` 或 `literal_value > 4000` 或分配列表项 `ident > 32`）整单回滚 → `STORAGE_CONFLICT`。
     - `inst.complete` / `inst.get`：第 `2` 层 `instance_id`（`INSTANCE_ID_INVALID`）；第 `3` 层 `INSTANCE_NOT_FOUND` →（仅 `complete`）`INSTANCE_IMMUTABLE`。
     - `inst.void_subtree`：第 `2` 层 ① `instance_id`（`INSTANCE_ID_INVALID`）→ ② `reason`（非普通文本 → `FORMAT_VALUE_INVALID`）→ ③ `voided_by`（若给出：词法非法报 `INSTANCE_ID_INVALID`；等于 `instance_id` 自指报 `FORMAT_VALUE_INVALID`）；第 `3` 层 ① 目标复合实例不存在 → `INSTANCE_NOT_FOUND` → ② 目标实例 `voided == true` → `INSTANCE_ALREADY_VOIDED` → ③ 若给出了 `voided_by`：不存在报 `INSTANCE_NOT_FOUND`，不属于同一执行、已作废或位于本次待作废子树内报 `FORMAT_VALUE_INVALID` → ④ `len(reason) > 255` → `STORAGE_CONFLICT`；执行作废时，仅将目标子树（沿 `parent_instance_id` 可达的全部 `COMPOSITE` 与 `LIST_ITEM_LEAF` 节点）中原本 `voided == false` 的行置为 `voided = true` 并写入本次 `reason` / `voided_by`，按 `run_instance.id ASC` 输出至 `ok["voided_ids"]`；子树中此前已 `voided == true` 的后代严格按 `R2` 保持原 `void_reason` / `voided_by` / `voided_at` 不覆写且不列入 `ok["voided_ids"]`。
   - **`eval.expression`（`4.3`）**：
     - 第 `1` 层：按 ① 外层空对象 `{}` 或直接属性值为 `null`、`{}`、`[]`（`FORMAT_STRUCTURE_INVALID`）→ ② 含未知顶层键（含传入 `"state"` → `FORMAT_KEY_UNKNOWN`）→ ③ 缺必填键 `"expression"`（`FORMAT_KEY_MISSING`）→ ④ 可选顶层容器键类型不符（`"types"` 非数组、`"dynamic_types"` 非对象、`"bindings"` 非对象 → `FORMAT_STRUCTURE_INVALID`）顺序核对；
     - 第 `2` 层：① 顶层标量参数检查：`"expression"` 非字符串（如整数、布尔、非空数组/对象 → `FORMAT_VALUE_INVALID`）→ 若给出 `"self_field"`，非字符串或 `lex.identifier` 失败（→ `FORMAT_VALUE_INVALID`）→ ② 第 `2a` 步表达式句法：对 `"expression"` 字符串调用 `syntax.expression`（空串 `""` 或不合表达式句法 → `EXPRESSION_INVALID`）→ ③ 第 `2b` 步环境绑定合法性：核对 `types`、`dynamic_types`、`bindings` 内部结构、绑定键名、类型定义与字面量值及 `bindings[self_field]` 非列表非可选非空约束（任一不合规 → `EVAL_BINDING_INVALID`）→ ④ 第 `2c` 步先解析整棵句法树全部 `{名字(.子字段)…}` 路径（`S11` 失败 → `EVAL_NAME_UNRESOLVED`），再按静态 `S12` 检查全部条件（失败 → `EVAL_TYPE_INVALID`）；
     - 第 `3` 层：按四值逻辑求值，非空单个值分支遇到“取值待定”运行时实际类型不相容 → `EVAL_PENDING_TYPE_INCOMPATIBLE`。
   - **`prob.*`（`4.4`）**：
     - `prob.table_config`：第 `2` 层 `kind`（若给出：非字符串或不在 14 种问题名中 → `PROBLEM_KIND_UNKNOWN`）。
     - `prob.record`：第 `2` 层 ① `execution_id`（`EXECUTION_ID_INVALID`）→ ② `kind`（不在 14 种问题名中 → `PROBLEM_KIND_UNKNOWN`）→ ③ `position`（链接期 3 种问题做 `lex.def_position` 失败报 `DEF_POSITION_INVALID`；填写期 11 种问题做 `lex.instance_position` 失败报 `INSTANCE_POSITION_INVALID`）→ ④ `candidate_sources`（若给出：链接期问题给此键或非数组报 `FORMAT_VALUE_INVALID`；元素按序查 `MATERIAL_POSITION_INVALID`）→ ⑤ `found_at`（子对象键与枚举检查；`kind == "校验"` 时先查 `position` 的 `DEF_POSITION_INVALID`，再查成员/版本/`check_text` 规则报 `FORMAT_VALUE_INVALID`；`kind == "核验"` 时查 `name` 14 项白名单报 `FORMAT_VALUE_INVALID`）→ ⑥ `judgment`（子对象键检查；`"系统计算"` 先查 `expression` 的 `syntax.expression` 失败报 `EXPRESSION_INVALID`，再查 `result` 四值枚举报 `FORMAT_VALUE_INVALID`；`"判断"` 先查 `conclusion`/`reason` 普通文本报 `FORMAT_VALUE_INVALID`，再按序查 `evidence[*]` 的 `MATERIAL_POSITION_INVALID`）→ ⑦ `cause_problem_id`（若给出：不匹配 `^p[1-9][0-9]*$` 或序号 `> 2147483647` → `PROBLEM_ID_INVALID`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② 填写期 `position` 指向的实例/列表项在本执行不存在或 `stage` 不符 → `INSTANCE_NOT_FOUND`，字段未声明 → `FIELD_NOT_DECLARED`，给出了 `candidate_sources` 但目标不是未带项标识的声明列表字段 → `FORMAT_VALUE_INVALID` → ③ 按序核对 `candidate_sources` 与 `judgment.evidence` 在本执行的 `MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS` → ④ `cause_problem_id` 在本执行不存在 → `PROBLEM_NOT_FOUND` → ⑤ 文字列宽超长（`def_position_text`/`found_at_text > 512`、`conclusion > 128`、`found_check_text`/`expr_text`/`reason > 2000`）→ `STORAGE_CONFLICT`。
     - `prob.append_step`：第 `2` 层 ① `execution_id`（`EXECUTION_ID_INVALID`）→ ② `problem_id`（`PROBLEM_ID_INVALID`）→ ③ `action`、`result`（非普通文本 → `FORMAT_VALUE_INVALID`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② 本执行下无该问题 → `PROBLEM_NOT_FOUND` → ③ 问题已有非空 `outcome` → `PROBLEM_ALREADY_RESOLVED` → ④ `len(action) > 64` 或 `len(result) > 2000` → `STORAGE_CONFLICT`。
     - `prob.resolve`：第 `2` 层 ① `execution_id`（`EXECUTION_ID_INVALID`）→ ② `problem_id`（`PROBLEM_ID_INVALID`）→ ③ `action`（不在 6 种动作中 → `FORMAT_VALUE_INVALID`）→ ④ `involved_fields`（若给出：非数组报 `FORMAT_STRUCTURE_INVALID`；按序查元素 `INSTANCE_POSITION_INVALID`；含根实例位置或重复项报 `FORMAT_VALUE_INVALID`）→ ⑤ `provided_by`、`provide_when`（若给出：非普通文本报 `FORMAT_VALUE_INVALID`）→ ⑥ 静态动作配对（非 `"记为暂缺"` 传了 `provided_by`/`provide_when`、`"记为暂缺"` 未同时传 `provided_by` 与 `provide_when`、`"自动解决"`/`"转为其他问题"`/`"用户补充解决"` 传了 `involved_fields`、或 `"交给用户"`/`"记为暂缺"` 未传 `involved_fields` → `FORMAT_VALUE_INVALID`）；第 `3` 层 ① `EXECUTION_NOT_FOUND` → ② `PROBLEM_NOT_FOUND` → ③ 问题已有非空 `outcome` → `PROBLEM_ALREADY_RESOLVED` → ④ 问题当前 `kind`/`hand_to` 与 `action` 流转不合法，或 `"交给设计"` 时 `blocks_field` 与是否传 `involved_fields` 不匹配 → `PROBLEM_TRANSITION_INVALID` → ⑤ 按 `involved_fields` 顺序核对本执行目标（实例或列表项不存在/`stage` 不符 → `INSTANCE_NOT_FOUND`；宿主复合实例已完成或已作废 → `INSTANCE_IMMUTABLE`；字段未声明 → `FIELD_NOT_DECLARED`；末段带 `[id]` 但字段非列表，或同一列表字段整字段与子项混传 → `FORMAT_VALUE_INVALID`）→ ⑥ `len(provided_by) > 255` 或 `len(provide_when) > 255` → `STORAGE_CONFLICT`。
     - `prob.get` / `prob.list`：第 `2` 层 `execution_id`（`EXECUTION_ID_INVALID`）→（仅 `get`）`problem_id`（`PROBLEM_ID_INVALID`）；第 `3` 层 `EXECUTION_NOT_FOUND` →（仅 `get`）`PROBLEM_NOT_FOUND`。
   - **`ai.*`（`4.5`）**：
     - `ai.validate_script`：若传 `text` 先做严格 JSON 解析（语法错误、重复键或顶层非对象 → `FORMAT_STRUCTURE_INVALID`），随后对脚本对象按顶层键（未知键 `FORMAT_KEY_UNKNOWN`、缺键 `FORMAT_KEY_MISSING`）→ `format`（非字符串报 `FORMAT_VALUE_INVALID`，不等于 `"baton-fake-ai/1"` 报 `FORMAT_UNSUPPORTED`）→ `steps`（非数组报 `FORMAT_STRUCTURE_INVALID`）→ 逐条 `steps[i]`（结构/动作三选一 `FORMAT_STRUCTURE_INVALID` → 未知键 `FORMAT_KEY_UNKNOWN` → 缺 `call_kind` `FORMAT_KEY_MISSING` → `call_kind`/`match`/`times`/动作值校验 `FORMAT_VALUE_INVALID`）顺序核对。
     - `ai.call` / `ai.call_sequence`：第 `2` 层（`call_sequence` 先核对 `calls` 为非空数组［非数组报 `FORMAT_STRUCTURE_INVALID`］并按 `calls[0..m-1]` 顺序对每笔调用做子对象第 `1` 层键检查与下方 ①–⑤ 检查，再统一执行第 ⑥ 步核对外层 `fake_ai`，全部通过才进入逐笔执行；单笔内顺序如下）① `call_kind`（非字符串或不在已实现调用集合 `{"抽取"}` 中 → `AI_CALL_KIND_UNSUPPORTED`）→ ② `model_instance`、`prompt_version`（若给出：不合标识符格式 → `FORMAT_VALUE_INVALID`）→ ③ `execution_id`（若给出 → `EXECUTION_ID_INVALID`）→ ④ `instance_position`（若给出：词法非法报 `INSTANCE_POSITION_INVALID`；未同时传 `execution_id` 或长度 `> 512` 报 `FORMAT_VALUE_INVALID`）→ ⑤ `input`（不合该 `call_kind` 固定输入结构/字面量规则 → `FORMAT_VALUE_INVALID`）→ ⑥ `fake_ai`（只要 `body` 顶层 `fake_ai` 自身不为 `null`、`{}`、`[]`，其非对象类型或一切内部结构/键/取值/内部 `null` 错误均在此调用 `ai.validate_script` 检查并统一映射为 → `FAKE_AI_SCRIPT_INVALID`）；第 `3` 层（每笔调用内顺序）① 若传了 `execution_id`：不存在报 `EXECUTION_NOT_FOUND`；若同时传了 `instance_position` 且其 `stage != execution.stage` 报 `FORMAT_VALUE_INVALID` → ② 若生效 `model_instance != "fake-default"`：在 `ai_model_instance` 不存在报 `MODEL_INSTANCE_NOT_FOUND`，实例或关联通道停用报 `MODEL_INSTANCE_DISABLED` → ③ 查 `ai_cache` 指纹：命中直接写复用日志并返回 `ok`；未命中则消费 `fake_ai`（无匹配记失败日志返 `FAKE_AI_NO_MATCH`；命中 `throw_error` 记失败日志返 `AI_INVOCATION_FAILED`；回复不合该 `call_kind` 固定 JSON 输出格式记失败日志返 `AI_OUTPUT_INVALID`；合格则写 `ai_cache` + 成功日志并返 `ok`）。

#### （四）新增 6 类前置 `state`、`export_state()` 快照切片与 `verify_post_state` 推导规则

1. **新增 6 类前置 `state` 与 `export_state()` 快照切片**：
   `finalized`、`designs`、`allocated_ids`、`executions` 四类既有切片完全复用第 7 小节（二）（五）的定义（阶段 4 所有能力均不允许出现 `corrupted_finalized`，且 `executions[*].plan` 在 `"已就绪"` / `"执行中"` / `"已结束"` 下均为可选）。新增的 `6` 类切片违反下列任一前置约束均抛 `CaseStateError`（不作为被测能力错误码）：

| 切片键（允许的能力族） | 前置 `state.<key>[*]` 元素字段白名单与跨表联合不变量 | `export_state()["<key>"][*]` 固定规范键序与排序规则 |
|---|---|---|
| `material_docs`（`src.*`、`inst.*`、`prob.*`） | 可选对象数组（允许 `[]`）。允许键：`["execution_id", "doc", "doc_no"?, "source", "content", "replaces_doc"?]`（`execution_id`、`doc`、`source`、`content` 必填）。约束：① `execution_id` 须存在于 `state.executions`；② `doc` 为整份位置 `"src/dN"`（`N >= 1`），若给 `doc_no` 须等于 `N`，同一 `execution_id` 下 `N` 必须从 `1` 开始连续递增 `{1, …, m}`（无跳号、不重复）；③ `source` 取 `"原始数据"` \| `"用户补充"`；④ `content` 至少含 `1` 个非空白字符、不含 `\u0000`、码点数 `<= 2147483647`；⑤ `replaces_doc` 仅 `source == "原始数据"` 可写，须指向同一 `execution_id` 中 `doc_no < N` 的另一条 `"原始数据"` 文档，且同一旧文档至多被替换一次 | 按 `(execution 在 run_execution 中的 id ASC, doc_no ASC)` 升序排列；每项固定键序：`["execution_id", "doc", "doc_no", "source", "char_count", "replaces_doc"?, "replaced_by"?, "content"]`（`replaces_doc` 仅替换旧文档时输出，`replaced_by` 仅已被后续文档替换时输出；不导出 `created_at`） |
| `instances`（`inst.*`、`prob.*`） | 可选对象数组（允许 `[]`），每项为一个 `node_kind == "COMPOSITE"` 的实例（`LIST_ITEM_LEAF` 节点内嵌在列表字段 `items[*].item_id` 中声明并落入 `run_instance`）。允许键：`["instance_id", "execution_id", "type", "parent_instance_id"?, "parent_field"?, "item_seq"?, "status"?, "voided"?, "void_reason"?, "voided_by"?, "materials"?, "fields"?]`（`instance_id`、`execution_id`、`type` 必填）。约束：① 全部 `instance_id` 与内嵌 `item_id` 匹配 `^[a-z][a-z0-9]*$`、`<= 32` 且全库全局唯一，未在 `allocated_ids` / `executions` 出现的按落库序自动补登进 `run_ident`；② `execution_id` 存在于 `state.executions`；根实例（无 `parent_instance_id`）禁写 `parent_field`/`item_seq`、`type == execution.entry_type`、同执行至多 `1` 个 `voided == false` 的根实例；子实例必写 `parent_instance_id`（同执行前置祖先复合实例，父子关系无环）与 `parent_field`（父类型声明的复合/定义字段，列表必写 `item_seq >= 1` 且活跃同槽位唯一，非列表禁写 `item_seq`），`type` 为 `state.finalized` 静态类型或 7 个 `R6` 内置复合类型且与父字段声明一致；③ `status` 默认 `"处理中"`（`"处理中"` \| `"已完成"`）；`voided` 默认 `false`（`true` 时必填普通文本 `void_reason` `<= 255`，可选 `voided_by` 指向同执行非自身且不在被作废子树内的复合实例；`false` 时禁写 `void_reason`/`voided_by`；父实例 `voided == true` 时子实例 `voided` 亦须为 `true`；落库时按 `state.instances` 数组顺序逐个插入 `COMPOSITE` 行，并在每个 `COMPOSITE` 行后紧接按其 `S4` 字段序与 `item_seq = 1..k` 插入该实例下值/引用列表的 `LIST_ITEM_LEAF` 行，其 `voided` / `void_reason` / `voided_by` 与所属 `COMPOSITE` 实例保持一致，`voided_by_instance_id` 在全部 `run_instance` 行插入后统一回填）；④ `materials` 默认 `[]`，每项 `{"position": …, "source": "上层传下"\|"回查并入"\|"用户补充"}` 且在本执行 `material_docs` 中存在且不越界；⑤ `fields` 为可选字段对象数组（未写出的声明字段默认按 `S4` 补齐 `"待处理"`，不得重复同一 `field`）：`fields[*]` 允许键为 `["field", "quantity"?, "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?, "result"?, "items"?]`（`field`、`status` 必填；`quantity` 若给须与类型声明一致）；内嵌 `result` 允许键为 `["value_kind", "value"?, "child_instance_id"?, "ref_target_id"?, "ref_position"?, "source", "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?]`，内嵌 `items[*]` 允许键在 `result` 基础上增加必填 `"item_id"`（`"下层实例"` 时须等于 `child_instance_id`）及可选 `"item_seq"`（若给须等于数组 `1`-based 序号 `1..k`）、可选 `"item_position"`（连同可选 `"ref_position"` 若给均须与外键推导位置一致）；写出项须满足第（六）部分全部值/出处/引用（`R3`/`G2`，其中同一活跃根树内因后续局部 `void_subtree` 作废子实例而留存的历史已落地 `child_instance_id` 与同根树引用允许重载，跨已作废旧根树或结构失效仍抛 `CaseStateError`）/列宽及字段级 `status` 与 `result.status` / `items[*].status` 一致性（`"待处理"` 禁带 `result` 或非空 `items`，非空列表按 `"受阻" > "待引导" > "暂缺" > "已确认"` 聚合）——`inst.*` 下字段与结果 `status` 禁写 `"受阻"`；`prob.*` 下允许写 `"受阻"` + `"blocked_by_problem": "pK"`，并在 `state.problems` 落库后校验 `pK` 属于同一执行、`hand_to == "设计"` 且 `blocks_field == true` | 按 `run_instance.id ASC` 导出全部 `node_kind == "COMPOSITE"` 的实例；每项结构与固定键序完全等于第（六）部分 `<InstanceSnapshot>`（不导出任何时间戳列） |
| `problems`（`prob.record` / `append_step` / `resolve` / `get` / `list`） | 可选对象数组（允许 `[]`）。允许键：`["problem_id", "problem_no"?, "execution_id", "kind", "position", "candidate_sources"?, "found_at", "judgment", "cause_problem_id"?, "steps"?, "hand_to"?, "outcome"?]`（`problem_id`、`execution_id`、`kind`、`position`、`found_at`、`judgment` 必填）。约束：① `execution_id` 存在于 `state.executions`；② `problem_id` 为 `"pN"`（`N >= 1`），若给 `problem_no` 须等于 `N`，同一 `execution_id` 下 `N` 从 `1` 连续递增 `{1, …, m}`；③ `kind`、`position`、`candidate_sources`、`found_at`、`judgment` 满足第（八）部分全部约束及同执行实例/素材存在性；④ `cause_problem_id` 若给出须指向同一执行中 `problem_no < N` 的问题；⑤ `steps` 默认 `[]`，每项 `{"step_no"?: i, "action": …, "result": …}` 从 `1` 连续递增且满足列宽；⑥ `hand_to` 与 `outcome` 组合满足 `chk_run_problem_lifecycle` 及该 `kind` 的问题表去向配置 | 按 `(execution 在 run_execution 中的 id ASC, problem_no ASC)` 升序排列；每项结构与固定键序完全等于第（八）部分 `<ProblemSnapshot>`（不导出 `created_at`、`resolved_at`） |
| `model_instances`（`ai.call`、`ai.call_sequence`） | 可选对象数组（允许 `[]`）。允许键：`["instance_key", "name"?, "provider_key"?, "provider_type"?, "provider_enabled"?, "model_id", "enabled"?, "is_default"?]`（`instance_key`、`model_id` 必填）。约束：`instance_key` 匹配 `^[a-zA-Z0-9._-]{1,64}$`、数组内唯一且不得为 `"fake-default"`；`name` 默认 `instance_key`（普通文本，`<= 128`）；`provider_key` 默认 `"prov-" + instance_key`（匹配 `^[a-zA-Z0-9._-]{1,64}$`，同 `provider_key` 的记录须具有相同 `provider_type` 与 `provider_enabled` 并共用同一行 `ai_provider_config`）；`provider_type` 默认 `"openai"`（取基线 6 种协议类型白名单之一：`agy-cli`、`openai`、`anthropic`、`gemini`、`claude-cli`、`codex-cli`）；`provider_enabled` 默认 `true`；`model_id` 非空白无控制字符且 `<= 128`；`enabled` 默认 `true`；`is_default` 默认 `false` | 按 `ai_model_instance.id ASC` 升序排列；每项固定键序：`["instance_key", "name", "provider_key", "provider_type", "provider_enabled", "model_id", "enabled", "is_default"]` |
| `ai_cache`（`ai.call`、`ai.call_sequence`） | 可选对象数组（允许 `[]`）。允许键：`["call_kind", "prompt_version"?, "model_instance"?, "input", "output", "fingerprint"?]`（`call_kind`、`input`、`output` 必填）。约束：`call_kind` 为已实现调用（`4.5` 为 `"抽取"`）；`prompt_version` 默认 `"v1"`；`model_instance` 默认 `"fake-default"`；`input` 与 `output` 分别通过该 `call_kind` 的固定输入与固定输出严格校验；按第（九）部分第 3 条对 `input` 剥离实例标识得到 `canonical_input` 并计算 64 位小写 hex SHA-256 指纹（若显式给出 `fingerprint` 必须与之逐字相等，且全数组指纹互不重复） | 按 `ai_cache.id ASC` 升序排列；每项固定键序：`["fingerprint", "call_kind", "prompt_version", "model_instance", "canonical_input", "output"]`（`canonical_input` 与 `output` 均按规范键序反序列化为 JSON 对象，不导出 `created_at`） |
| `ai_call_logs`（`ai.call`、`ai.call_sequence`） | 可选对象数组（允许 `[]`），支持预置直调日志与 `4.5` 框架日志。允许键：`["instance_key"?, "provider_type"?, "model_id"?, "call_kind"?, "prompt_version"?, "fingerprint"?, "cache_hit"?, "execution_id"?, "instance_position"?, "status", "prompt", "reply"?, "error_message"?]`（`status`、`prompt` 必填）。约束：`status` 取 `"SUCCESS"` \| `"FAILED"`；`prompt` 为长度 `>= 1` 字符串；要么为直调日志（`call_kind`、`prompt_version`、`fingerprint`、`execution_id`、`instance_position` 均不写，`cache_hit` 省略或 `false`），要么为框架日志（`call_kind`、`prompt_version`、`fingerprint`［64 位小写 hex］、`cache_hit`［布尔］必填；`execution_id` 若给须存在于 `state.executions`；`instance_position` 若给须同时给 `execution_id`、符合 `lex.instance_position`、`stage == execution.stage` 且 `<= 512`） | 按 `ai_call_log.id ASC` 升序排列；排除 `id`、`request_id`、`duration_ms`、`created_at` 四个非确定性物理列，仅导出确定性业务审计列，固定键序：`["instance_key"?, "provider_type"?, "model_id"?, "call_kind"?, "prompt_version"?, "fingerprint"?, "cache_hit", "execution_id"?, "instance_position"?, "status", "prompt", "reply"?, "error_message"?]`（值为 `NULL` 的可选列省略，`cache_hit` 为布尔，`execution_id` 还原为执行标识字符串） |

2. **`20` 个有状态能力的 `verify_post_state` 机械推导与比对规则**：
   - **通用不变量**：全部 `20` 个有状态能力均不修改类型库与执行主表（`after["library"] == before["library"]` 且 `after["executions"] == before["executions"]` 恒成立）；`6` 个只读能力（`src.read_doc`、`src.list_docs`、`src.locate_quote`、`inst.get`、`prob.get`、`prob.list`）与 `2` 个恒拒绝能力（`src.update_doc`、`src.delete_doc`）无论返回 `ok` 还是 `error` 恒有 `expected_after = before`；其余 `12` 个写能力中，除 `ai.call` / `ai.call_sequence` 进入第 `3` 层调用期产生的 `FAKE_AI_NO_MATCH` / `AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID` 按规范留痕外，一切其他 `{"error": ...}` 返回（含顶层非对象、第 `1`–`2` 层错误、`G4` `INSTANCE_IMMUTABLE`、`STORAGE_CONFLICT` 回滚、`ai.*` 前置错误）恒有 `expected_after = before`（零脏数据、零 `run_ident` 消耗）。
   - **写操作成功（及 `ai.*` 调用期失败留痕）时的唯一 `expected_after` 推导**：
     - `src.register_doc`：`allocated_ids` 不变；`material_docs` 在所属执行分组末尾插入由 `ok["doc"]` 构造的文档项（若带 `replaces_doc`，同执行内被替换旧文档项原地增加 `"replaced_by": ok["doc"]["doc"]`）。
     - `inst.create_root`：若 `ok["instance"]["instance_id"]` 已在 `before["allocated_ids"]` 中（首次根实例复用 `execution_id`）则 `allocated_ids` 不变，否则（旧根实例作废后重建根实例）`allocated_ids` 末尾追加该新标识；`instances` 末尾追加 `ok["instance"]`。
     - `inst.create_child`：`allocated_ids` 末尾追加 `ok["instance"]["instance_id"]`（必不在 `before["allocated_ids"]` 中）；`instances` 末尾追加 `ok["instance"]`。
     - `inst.append_material`：`allocated_ids`、`material_docs` 不变；`instances` 中仅目标实例替换为 `ok["instance"]`，且核对其仅 `materials` 末尾新增 `1` 条，其余属性与 `fields` 完全不变。
     - `inst.put_field`：若本次落地了 `k`（`k >= 1`）个值类型或引用列表项，则 `allocated_ids` 末尾按 `item_seq = 1..k` 追加 `[it["item_id"] for it in ok["instance"]["fields"][f_idx]["items"]]`（均不在 `before["allocated_ids"]` 中），否则 `allocated_ids` 不变；`instances` 中仅目标实例替换为 `ok["instance"]`，且核对其除目标 `field` 外其余字段与 `materials` 完全不变。
     - `inst.complete`：`allocated_ids`、`material_docs` 不变；`instances` 中仅目标实例的 `"status"` 由 `"处理中"` 变为 `"已完成"`，其余一切不变。
     - `inst.void_subtree`：`allocated_ids`、`material_docs` 不变（`G3`）；先从 `before["instances"]` 沿 `parent_instance_id` 找出以 `inp["instance_id"]` 为根的子树中原本 `voided == false` 的全部 `COMPOSITE` 实例集合 `newly_voided_comps` 及其下属值/引用列表项 `LIST_ITEM_LEAF` 标识集合 `newly_voided_leaves`，核对 `ok["voided_ids"]` 无重复、集合精确等于 `newly_voided_comps ∪ newly_voided_leaves` 且其中 `COMPOSITE` 子序列顺序与 `before["instances"]` 一致（预置单步用例中按落库 `run_instance.id ASC` 顺序完全确定）；`expected_after["instances"]` 长度与顺序不变（`R2`），仅 `newly_voided_comps` 中的复合实例置 `"voided": true, "void_reason": inp["reason"]`（若输入含 `"voided_by"` 则写出 `"voided_by": inp["voided_by"]`，否则省略），其余实例（含子树中此前已 `voided == true` 的后代实例，原样保留其旧 `void_reason` / `voided_by`）一字不变。
     - `prob.record`：`allocated_ids`、`material_docs`、`instances` 不变；`problems` 在所属执行分组末尾追加 `ok["problem"]`。
     - `prob.append_step`：`allocated_ids`、`material_docs`、`instances` 不变；`problems` 中仅目标问题替换为 `ok["problem"]`（核对其仅 `steps` 末尾追加 `1` 步）。
     - `prob.resolve`：`allocated_ids`、`material_docs` 不变；`problems` 中仅目标问题替换为 `ok["problem"]`；`instances` 按第（八）部分第 3 条规则将 `involved_fields` 命中的字段（及对应 `result` / `items[*]`）同步更新为目标状态（其余实例与字段一字不变）。
     - `ai.call`：`model_instances` 不变；调用期命中缓存时 `ai_cache` 不变、`ai_call_logs` 末尾追加 `1` 条 `cache_hit: true, status: "SUCCESS"` 记录；未命中且成功时 `ai_cache` 末尾追加 `1` 条新缓存、`ai_call_logs` 末尾追加 `1` 条 `cache_hit: false, status: "SUCCESS"` 记录；调用期报 `AI_OUTPUT_INVALID` / `FAKE_AI_NO_MATCH` / `AI_INVOCATION_FAILED` 时 `ai_cache` 不变、`ai_call_logs` 末尾追加 `1` 条按第（九）部分第 4 条构造的 `cache_hit: false, status: "FAILED"` 记录。
     - `ai.call_sequence`：从 `state_0 = before` 出发，对已执行的每笔调用依次递推应用 `ai.call` 的状态转移函数得到唯一 `expected_after`（若某笔报错中止，后续未执行调用不产生任何日志或缓存）。

#### （五）`4.1` 素材文档与 `4.6` 出处定位精确规则

1. **Unicode 码点字符位置统一标准**：
   - 文档正文 `content` 的字符序号一律按 **Unicode 码点（code point，从 `1` 开始的闭区间 `1..char_count`）** 计算，不按 UTF-16 `char` 代码单元或 UTF-8 字节计数（Python `3` 中 `len(content)` 即 `char_count`、切片 `src/dN/a~b` 即 `content[a - 1 : b]`；Java `21` 中使用 `content.codePointCount(0, content.length())` 与 `content.offsetByCodePoints`）；
   - 文档正文允许包含换行符 `\n`、`\r`、制表符 `\t`、英文双引号 `"` 及四字节增补平面字符，原样保存不裁剪首尾换行；仅拒绝无任何非空白字符的空/纯空白文档及含 `\u0000` 字节的文档（报 `MATERIAL_CONTENT_EMPTY`）。
2. **`R4` 文档替换与不可变规则（`4.1`）**：
   - 按该执行已登记文档的最大序号 `+ 1` 分配 `src/d1`、`src/d2`……；库表 `source_kind` 码与 JSON 中文取值映射为 `RAW_DATA` ↔ `"原始数据"`、`USER_SUPPLEMENT` ↔ `"用户补充"`；
   - `replaces_doc` 仅允许在 `source == "原始数据"` 时传入整份文档位置 `"src/dK"`（传带 `起~止` 的片段位置报 `MATERIAL_POSITION_INVALID`；`source == "用户补充"` 时传 `replaces_doc` 报 `MATERIAL_REPLACE_INVALID`）；目标 `"src/dK"` 必须在本执行中存在（不存在报 `MATERIAL_DOC_NOT_FOUND`），且其自身 `source == "原始数据"` 且尚未被其他文档替换（否则报 `MATERIAL_REPLACE_INVALID`）；
   - 替换登记成功后，旧文档 `"src/dK"` 原样保留，`src.read_doc` 读取 `"src/dK"` 或 `"src/dK/起~止"` 仍返回原文本并附 `"replaced_by": "src/dM"`；
   - 对已存在的文档调用 `src.update_doc` 或 `src.delete_doc`，在通过第 `0`–`2` 层格式词法及执行/文档存在性检查后，无条件返回 `MATERIAL_DOC_IMMUTABLE` 且前后数据库状态不变。
3. **原文引文机械定位规则（`4.6` `src.locate_quote`）**：
   - `scope` 为非空素材位置数组，每项为整份文档 `"src/dN"`（等价于 `"src/dN/1~char_count"`）或片段 `"src/dN/a~b"`（`b > char_count` 报 `MATERIAL_RANGE_OUT_OF_BOUNDS`）；`quote` 必须为长度 `>= 1` 且不含 `\u0000` 的字符串（否则报 `QUOTE_INVALID`）；
   - 对 `scope` 中的每个区间 `(doc_no, seg_start, seg_end)` 独立取切片 `slice_text`（不跨不同 `scope` 元素拼接），以步长 `1` 码点扫描**全部可能重叠的精确子串命中**（例如 `"ababa"` 中查找 `"aba"` 在相对起点 `0` 和 `2` 命中两处），将每处命中换算为文档绝对位置三元组 `(doc_no, seg_start + rel_offset, seg_start + rel_offset + quote_cp_len - 1)`；
   - 对汇总后的绝对位置三元组**按 `(doc_no, abs_start, abs_end)` 去重**（同一文档同一绝对区间被两个重叠 `scope` 窗口重复覆盖算同一处物理原文；不同起止或不同文档算不同处）：去重后命中数为 `0` 返回 `{"error": "QUOTE_NOT_FOUND"}`；命中数 `>= 2` 返回 `{"error": "QUOTE_AMBIGUOUS"}`；命中数恰好为 `1` 返回唯一绝对位置 `{"ok": {"position": "src/dN/起~止", "doc": "src/dN", "start": 起, "end": 止, "quote": quote}}`，并满足往返不变量 `src.read_doc(execution_id, position).text == quote`。

#### （六）`4.2` 实例快照、提取结果固定结构与值字符串统一表示法

1. **`InstanceSnapshot` 固定键序**（仅针对 `node_kind == "COMPOSITE"` 的实例；`LIST_ITEM_LEAF` 节点内嵌在所属列表字段的 `items[*].item_id` 与 `item_position` 中展示）：
   `["instance_id", "execution_id", "position", "node_kind", "type_kind", "type", "parent_instance_id"?, "parent_field"?, "item_seq"?, "status", "voided", "void_reason"?, "voided_by"?, "materials", "fields"]`
   - `position`：由外键链机械推导的规范实例位置字符串（如根实例 `"inst/goal_s[r01]"`、复合子实例 `"inst/goal_s[r01]/indicator[r02]"`、复合列表项 `"inst/team_s[r01]/members[r03]"`）；
   - `node_kind` 固定为 `"COMPOSITE"`；`type_kind` 在定稿静态复合类型与 `R6` 内置定义/部件复合类型实例上固定为 `"STATIC_OR_BUILTIN"`（`7.1` 动态复合类型实例为 `"DYNAMIC"`）；`status` 映射为 `PROCESSING` ↔ `"处理中"`、`COMPLETED` ↔ `"已完成"`；
   - `materials[*]`：固定键序 `["position", "source"]`（`source` 映射为 `INHERITED` ↔ `"上层传下"`、`LOOKBACK` ↔ `"回查并入"`、`USER_SUPPLEMENT` ↔ `"用户补充"`）；
   - `fields[*]`（严格按所属类型定义的 `S4` 字段顺序输出全部字段）：固定键序 `["field", "quantity", "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?, "result"?, "items"?]`（`status` 映射为 `PENDING` ↔ `"待处理"`、`CONFIRMED` ↔ `"已确认"`、`AWAITING_GUIDE` ↔ `"待引导"`、`BLOCKED` ↔ `"受阻"`、`MISSING_TEMP` ↔ `"暂缺"`）：
     - 非列表字段（`"必填"` / `"可选"`）：不写 `items`；有提取结果时写 `"result": <ExtractionResult>`，无提取结果（如 `"待处理"`、已确认无值的 `"可选"` 空字段、缺失未填的 `"待引导"` / `"暂缺"`）时省略 `result`；
     - 列表字段（`"列表"`）：不写 `result`；恒写出 `"items": [<ListExtractionResult>…]`（`0` 项或因 `G1` 未落地时均为 `[]`，结合字段级 `status` 无损区分“未处理 `待处理 + []`”“确认空列表 `已确认 + []`”“因重复受阻未落地 `受阻 + []`”“因未列全待引导 `待引导 + []`”）。
2. **`ExtractionResult` / `ListExtractionResult` 固定键序与输入白名单**：
   - 单值 `ExtractionResult`：`["value_kind", "value"?, "child_instance_id"?, "ref_position"?, "ref_target_id"?, "source", "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?]`；
   - 列表项 `ListExtractionResult`：在开头增加列表项唯一标识与位置 `["item_seq", "item_id", "item_position", "value_kind", ...]`（其中 `value_kind == "下层实例"` 时 `item_id == child_instance_id`）；
   - `value_kind` 四种取值：`LITERAL` ↔ `"字面量"`（写 `"value"` 规范字符串）、`COMPOSITE` ↔ `"下层实例"`（写 `"child_instance_id"`）、`REF` ↔ `"引用"`（写 `"ref_target_id"` 与由外键推出的 `"ref_position"`）、`DEF_DATA` ↔ `"定义数据"`（写 `"child_instance_id"`，指向类型为 `def/core/value_type_def` 或 `def/core/composite_type_def` 的 `R6` 实例）；
   - `source` 固定键序：`["kind", "basis_positions"?, "materials"]`，其中 `kind` 映射为 `ORIGINAL` ↔ `"原文"`、`LOOKBACK` ↔ `"原文（回查）"`、`INFERENCE` ↔ `"推断"`、`DEFINITION` ↔ `"定义"`、`USER_SUPPLEMENT` ↔ `"用户补充"`；仅当 `kind == "推断"` 时写出 `"basis_positions": [实例位置…]`（允许 `[]` 或非空数组），全部五种出处均写出非空 `"materials": [素材位置…]`；**出处种类与宿主类型配对硬约束**：宿主实例属于 7 个 `R6` 内置定义/部件复合类型（`def/core/value_type_def`、`def/core/composite_type_def`、`def/core/field`、`def/core/list_spec`、`def/core/param`、`def/core/argument`、`def/core/check`）时，其字段（`value_kind` 为 `"字面量"` 或 `"下层实例"`）的 `source.kind` 必须为 `"定义"`；宿主实例为普通静态业务复合类型时，仅定义字段（`value_kind == "定义数据"`）的 `source.kind` 为 `"定义"`，其余字段写 `"定义"` 或定义字段写非 `"定义"` 均报 `FIELD_VALUE_INVALID`；
   - **`inst.put_field` 输入 `result` / `items[*]` 允许键白名单与状态一致性规则**：输入 `result` 与 `items[*]` 的允许键集合完全统一为 `{"value_kind", "value"?, "child_instance_id"?, "ref_target_id"?, "source", "status", "provided_by"?, "provide_when"?}`（`value_kind`、`source`、`status` 无条件必填；载荷条件键随 `value_kind` 严格三选一；`source` 允许键为 `{"kind", "basis_positions"?, "materials"}`，`basis_positions` 仅 `kind == "推断"` 时可传、省略时按 `[]` 处理且输出快照恒写出）；输入严禁传入由系统分配、外键推导或问题流转写入的 `item_id`、`item_position`、`ref_position`、`blocked_by_problem` 以及 `item_seq`（误传任一未允许键均在第 `2` 层报 `FORMAT_KEY_UNKNOWN`；`items[*]` 按数组位置隐式编号为 `item_seq = 1..k`）。字段级 `status == "待处理"` 严格表示无已落地提取结果（禁带 `result` 或非空 `items`）；`result.status` 与 `items[*].status` 在 `inst.put_field` 中仅允许取 `{"已确认", "待引导", "暂缺"}`（`"暂缺"` 时该结果项同样必写合法普通文本 `provided_by` 与 `provide_when`，非 `"暂缺"` 禁写）；当传入 `result` 时字段级 `status`（及 `"暂缺"` 的 `provided_by`、`provide_when`）必须与 `result` 逐字一致；当传入非空 `items` 时字段级 `status` 必须等于 `items[*].status` 按优先级 `"待引导" > "暂缺" > "已确认"` 聚合出的最高优先级状态（聚合为 `"暂缺"` 时字段级 `provided_by`、`provide_when` 必须与首个 `"暂缺"` 项逐字一致）——违反上述任一状态配对或一致性规则均在第 `2` 层报 `FORMAT_VALUE_INVALID`；非列表字段传 `items`（含 `items: []`）、列表字段传 `result`（列表字段省略 `items` 与传 `items: []` 等价，均表示 `0` 项）、或 `"必填"` 字段不传 `result` 却将 `status` 置为 `"已确认"`，均在第 `3` 层报 `FIELD_VALUE_INVALID`。
3. **内置值类型与 `def/core/type_ref` 值字符串统一表示法，及 `4.2` 专项存储细则**：
   - **跨 `4.2` `inst.put_field`、`4.3` `eval.expression` 与 `4.5` `ai.call` 的值字符串统一表示法**（对齐规范 `一、5`、附录 A 与 `baton-types/2`）：
     1. `def/core/text`（普通文本）：JSON 字符串直接存文本内容本身，不加表达式专用的外层英文双引号；校验规则同 `reference_model.text_ok`（即 `lex.literal("text", '"' + s + '"')` 通过）：至少含 `1` 个非空白字符、不含英文双引号 `"`、不含控制字符（Unicode `Cc` 及 `\u2028`、`\u2029`）；
     2. `def/core/text`（附录 A 三处语言原文字段特例——仅当宿主为 `def/core/composite_type_def#sentence`、`def/core/check#content` 或 `def/core/argument#value` 时）：不加外层包装引号，存语言原文字符串，允许包含英文双引号 `"`，至少含 `1` 个非空白字符且不含控制字符（同 `reference_model.text_ok(v, quotes=True)`；语言句法与 `S` 组静态规则检查归 `7.2` 动态定义静态检查步骤执行，`4.2` 存储层不越界拦截）；
     3. `def/core/number`：与 `lex.literal("number", s)` 完全一致（如 `"0.5"`、`"-3"`、`"95"`）；
     4. `def/core/boolean`：与 `lex.literal("boolean", s)` 完全一致（仅 `"是"` 或 `"否"`）；
     5. `def/core/time_point`：与 `lex.literal("time_point", s)` 完全一致（如 `"2026-12-31"`、`"2026-12-31 18:00"`，`00:00` 省略）；
     6. `def/core/time_span`：与 `lex.literal("time_span", s)` 完全一致（如 `"2026-09-01 ~ 2026-11-30"`，止为 `23:59` 省略）；
     7. `def/core/relative_time`：与 `lex.literal("relative_time", s)` 完全一致（事件名带英文双引号，如 `"\"上线\" 后 30 天"`）；
     8. `def/core/type_ref`：不加外层引号的类型名字符串——在 `4.2` `inst.put_field`（`value_type_def#base`、`field#type`、`param#type`）中须通过 `lex.type(s)`（含内置类型、带或不带版本的静态类型、定义内部 `{字段路径}`）或为无 `#` 成员的 `dyn/…` 动态类型身份（`lex.def_position(s)` 通过且无 `member`）；在 `4.3` `eval.expression` 的 `bindings` 中须为内置类型、`types` 中已存在的 `def/…@N`、或 `dynamic_types` / `bindings` 中已声明的 `dyn/…`。
   - **`{base}` 与静态业务类型上 `{…}` 动态类型字段的处理边界**：
     - `def/core/value_type_def` 上的 `options`、`min_value`、`max_value`（声明 `type` 为 `"{base}"`）：当写入非空字面量时读取本实例当前已写入的 `base` 字段 `literal_value`——若 `base` 尚未写入提取结果或不是 `6` 种内置值类型之一，返回 `FIELD_VALUE_INVALID`；否则按该 `base` 的字面量规则校验值（不合法报 `FIELD_VALUE_INVALID`）。若本实例 `options` / `min_value` / `max_value` 已存有字面量，事后重写 `base` 导致已存字面量在新 `base` 下不合法（或清空 `base`）的，同样报 `FIELD_VALUE_INVALID`。无字面量写入的状态更新不依赖 `base`；
     - 静态业务类型上的动态值类型字段（`type` 为 `"{path}"` 且沿 `S16` 解析到 `def/core/value_type_def`）：调 `inst.create_child` 报 `FIELD_KIND_MISMATCH`；调 `inst.put_field` 做无提取结果的状态更新直接放行，写入有值 `"字面量"` 时沿 `S16` 路径读取本实例（或已绑定的前序子实例/被引用项）对应定义字段已绑定的 `def/core/value_type_def` 实例的 `base`（6 种内置值类型之一）校验字面量规范写法（前序定义数据未就绪或 `base` 非 6 种内置值类型或字面量不合该 `base` 规范写法，均报 `FIELD_VALUE_INVALID`；`options` / `min_value` / `max_value` 值域限定检查归 `7.1`）；
     - 静态业务类型上的动态复合类型字段（`type` 为 `"{path}"` 且沿 `S16` 解析到 `def/core/composite_type_def`）：`7.1` / `7.2` 建 `run_dynamic_type` 表之前，`4.2` 不创建 `DYNAMIC` 实例——在该字段上调 `inst.create_child` 报 `FIELD_KIND_MISMATCH`；调 `inst.put_field` 允许更新无提取结果的字段状态（含可选空 `"已确认"` 或 `0` 项列表 `"已确认" + items: []`），传入非空提取结果报 `FIELD_VALUE_INVALID`。
   - **重复 `put_field` 边界、`child_instance_id` 归属核验、列表项标识分配与根实例作废重建细则**：
     - 重复 `put_field` 边界：未分配任何 `run_instance` 节点的非列表单值值字段或单值引用字段（规范 `五、4`“还没被用到的字段，重试不算变动”），在宿主实例 `"处理中"` 且未作废时允许再次调用 `inst.put_field` 替换其提取结果与出处；凡该字段已落地关联了 `run_instance` 节点（即已有 `list_item_instance_id IS NOT NULL` 的非空列表项，或已有 `child_instance_id IS NOT NULL` 的复合/定义子实例），一律禁止再通过 `inst.put_field` 重写或清空（再次调用报 `FIELD_VALUE_INVALID`；问题联动改状态走 `4.4` `prob.resolve`，重列或重填走 `五、15` `inst.void_subtree` 作废宿主实例后重建）；
     - `child_instance_id` 归属核验：`value_kind` 为 `"下层实例"` 或 `"定义数据"` 时，`child_instance_id` 必须存在于同一 `execution_id`、`node_kind == "COMPOSITE"`、`voided == false`，且 `parent_instance_id == 当前实例`、`parent_field_ident == field`、非列表字段 `child.item_seq IS NULL`、列表第 `i` 项（`1`-based）`child.item_seq == i`，子实例类型与本字段声明一致；违者报 `FIELD_VALUE_INVALID`；
     - 列表项 `run_ident` 分配顺序：首次向值类型列表或引用列表落地 `k` 项（`items` 长度 `k >= 1`）时，在全部校验（含 `literal_value <= 4000` 等列宽检查）通过后，按 `item_seq = 1, 2, …, k` 顺序依次从 `run_ident` 分配新递增标识并插入 `k` 行 `node_kind = 'LIST_ITEM_LEAF'` 的 `run_instance`；复合列表项直接复用此前 `inst.create_child` 已分配的 `child_instance_id`（`list_item_instance_id = child_instance_id`），不重复分配标识；
     - 根实例创建与作废后重建（`inst.create_root`）：同一执行存在未作废根实例时报 `ROOT_INSTANCE_ALREADY_EXISTS`；该执行首次创建根实例时复用 `ident = execution_id`（位置 `inst/<stage>[<execution_id>]`）；当该执行此前的根实例已通过 `inst.void_subtree` 作废（`voided = 1`）后再次调用 `inst.create_root` 时，严格遵守 `G3` 不复用已作废的 `execution_id`，从 `run_ident` 分配全新递增标识 `<new_id>` 建立新活跃根实例，位置为 `inst/<stage>[<new_id>]`。

#### （七）`4.3` 表达式求值语义（`TC-EVAL`）

1. **环境绑定（`types`、`dynamic_types`、`self_field`、`bindings`）JSON 表达**（所有值字符串严格遵循第（六）部分第 3 条统一表示法）：
   - `"types"`（可选数组）：已定稿静态类型定义列表（格式同 `check.design` 的 `finalized`；内置 `builtin.json` 自动内置加载）；
   - `"dynamic_types"`（可选对象）：键为无 `#` 成员的 `"dyn/…"` 动态类型身份，值为动态值类型 `{"kind": "value_type", "base": "def/core/...", "options": [字面量…], "options_ordered": bool, "min_value"?: 字面量, "max_value"?: 字面量}`（满足附录 A `value_type_def` 四条不变量）或动态复合类型 `{"kind": "composite_type", "fields": [{"identifier": …, "quantity": …, "type"?: …, "ref_target"?: …}, …]}`；
   - `"self_field"`（可选字符串）：仅求值列表字段上 `scope == "每项"` 的字段校验时传入该列表字段标识符（此时 `bindings[self_field]` 表示“当前这一项”的单个值而非整张列表，禁写 `"optional": true` 或 `"empty": true`，对其做 `{self_field} 为空` 按 `S12` 报 `EVAL_TYPE_INVALID`）；
   - `"bindings"`（可选对象，默认 `{}`）：键为字段标识符 `f` 或 `"$p"`，禁止 JSON `null`；顶层单值绑定通过 `"optional"?: bool` 声明数量是 `"可选"`（`true`）还是 `"必填"`（默认 `false`），复合实例与定义字段的内部 `fields` 子字段禁写 `"optional"`（数量与声明类型直接取自类型定义），分 5 类书写：
     1. 值类型单值：有值 `{"type": "<类型名>", "value": "<规范写法字符串>", "optional"?: bool, "pending"?: true}`（`"type"` 为 `"dyn/…"` 自动视为静态期取值待定；内置值类型来自 `{base}` 槽位时可显式标 `"pending": true`）；空可选单值 `{"type": "<类型名>", "empty": true, "optional"?: true, "pending"?: true}`（写 `"empty": false` 或同时写 `"optional": false` 报 `EVAL_BINDING_INVALID`）；
     2. 定义字段（`def/core/value_type_def` 或 `def/core/composite_type_def`，恒为 `"必填"`，禁写 `"optional"` 或 `"empty"`）：`{"type": "def/core/value_type_def"|"def/core/composite_type_def", "defined_type": "dyn/...", "fields": { <附录 A 全部声明子字段绑定> }}`（其中 `value_type_def` 的 `options`、`min_value`、`max_value` 子字段自动标记 `pending = true`，运行时类型取 `fields.base.value`；路径终点停在定义字段本身时指动态类型 `"dyn/..."` 及其规格，继续取子字段时进入 `fields`）；
     3. 复合类型单值：有值 `{"type": "def/...@N"|"def/core/..."|"dyn/...", "optional"?: bool, "fields": { <所属类型全部声明子字段绑定> }}`；空可选复合值 `{"type": "...", "empty": true, "optional"?: true}`；
     4. 列表值（恒为 `"列表"`，禁写 `"optional"` 或 `"empty"`）：`{"type": "<元素类型名>", "pending"?: true, "items": [ <元素值条目（可带 "item_id": "m1"）>, ... ]}`，引用列表写作 `{"kind": "ref_list", "target_type": "<被引用最终元素类型>", "pending"?: true, "items": [ {"item_id"?: "d1", "kind": "ref", "target_id": "m1", "target": <目标条目>}, ... ]}`（空列表即 `"items": []`）；
     5. 引用单值：有值 `{"kind": "ref", "target_id": "m1", "optional"?: bool, "target": <被引用项条目（可嵌套 ref 表示链式引用）>}`；空可选引用 `{"kind": "ref", "target_type": "<被引用最终元素类型>", "empty": true, "optional"?: true, "pending"?: true}`。
2. **空值路径、运行时取值待定相容性（`EVAL_PENDING_TYPE_INCOMPATIBLE`）与四值逻辑**：
   - `{path} 为空` / `{path} 不为空`：若路径途中经过 `empty: true` 的空可选复合字段或空可选引用，或起点为空可选复合参数，对照类型定义查看路径终点字段声明的 `quantity`——终点为 `"列表"` 时视为元素类型已知的空列表 `[]`，终点不是 `"列表"` 时视为空单个值（`empty: true`）；两者在 `为空` 下均为 `"成立"`、在 `不为空` 下均为 `"不成立"`，并在其余六种二元运算中同样按该终点区分出的空列表 `[]` 或空单个值参与计算；
   - 其余六种二元运算（`属于`、`不属于`、`等于`、`不等于`、`不低于`、`不高于`）：① 先判“没有值的单个值”（左或右为 `empty: true` 的空单个值直接得 `"因空不成立"`；空列表 `items: []` 不是空单个值，照常计算）；② 再判运行时“取值待定”实际类型相容性——`等于`/`不等于` 非类型比较要求两边运行时底层类型完全一致，`属于`/`不属于` 右为集合或列表要求元素底层类型一致、右为单个非类型值要求右为 `def/core/time_span` 且左为 `def/core/time_point`，`不低于`/`不高于` 若任一边是 `options_ordered == true` 的动态值类型要求两边同属同一个 `"dyn/…"` 位置，否则要求两边底层内置值类型相同且属于 `{"def/core/number", "def/core/time_point", "def/core/relative_time"}`，任何一处不相容立即中止求值返回 `EVAL_PENDING_TYPE_INCOMPATIBLE`（不被外层 `且`/`或` 另一分支掩盖）；③ 最后按具体值运算得出 `"成立"`、`"不成立"` 或 `"不清楚"`；
   - 四值逻辑组合表：`非` 将 `"成立"` ↔ `"不成立"` 互换，`"不清楚"` 与 `"因空不成立"` 保持不变；`且` 按优先级 `"不成立" > "因空不成立" > "不清楚" > "成立"` 取最高项；`或` 按优先级 `"成立" > "不清楚" > "因空不成立" > "不成立"` 取最高项；顶层 `passed` 当且仅当 `result == "成立"` 时为 `true`。
3. **同一事件跨单位相对时间比较（公历 400 年 `146,097` 日无溢出序数算法）及引用/复合/`属于` 比较**：
   - 相对时间 `等于`/`不等于` 严格按规范写法比较（`二、4`）；`不低于`/`不高于` 在事件名不同时恒得 `"不清楚"`，事件名相同时使用 64 位有符号整数无溢出公历序数日函数在完整一个公历 400 年闰年周期（`2000-01-01` 至 `2399-12-31`，共 `146,097` 个事件日期，覆盖整百非闰年 `2100`/`2200`/`2300` 与四百年闰年 `2000`）上按 `1 周 = 7 天`、`m 个月` 对日（当月无该日取月末最后一天）计算偏移序数日——全部 `146,097` 日均满足得 `"成立"`，全部均不满足得 `"不成立"`，其余得 `"不清楚"`；
   - 引用沿链式引用追到最终非引用列表项（两边都是引用只比最终项 `item_id` 身份 `E1`，单边引用解引用按内容 `E2` 比）；复合值按类型身份相同且全部声明字段逐一相等比较（定义字段子项按 `defined_type` `"dyn/…"` 身份比较，两个空可选子字段判相等，一空一非空判 `"不成立"`）；`属于`/`不属于` 动态值类型（含 `value_type_def` 定义字段或指向动态值类型的 `type_ref`）在左边自身并非该 `"dyn/…"` 时先核对底层内置类型等于 `base`（不等直接 `"不成立"`），再以四值逻辑 `且` 组合 `options`、`min_value`、`max_value` 约束。

#### （八）`4.4` 问题表配置、问题记录与字段状态联动（`TC-PROB`）

1. **问题表全部 14 种问题的静态配置（`prob.table_config`）**：
   固定按规范 `五、11` 问题表原顺序输出全部 14 条，每条 `ProblemConfig` 固定键序：`["kind", "phase", "default_action", "default_treatment", "hand_to", "blocks_field", "target_field_status"?, "handler_registered"]`（`4.4` 中 `handler_registered` 统一为 `false`）：

| 序号 | `kind`（库表码） | `phase` | `default_action` | `default_treatment` | `hand_to` | `blocks_field` | `target_field_status` | `handler_registered` |
|---|---|---|---|---|---|---|---|---|
| 1 | `"缺失"`（`MISSING`） | `"填写"` | `"LOOKUP_OR_RELIST"` | `"值：按查找顺序接着找（回查、推断）。列表：重新列项"` | `"用户"` | `true` | `"待引导"` | `false` |
| 2 | `"来源不成立"`（`SOURCE_INVALID`） | `"填写"` | `"REVOKE_AND_NEXT_LOOKUP"` | `"撤销这个值，按查找顺序从下一步接着找"` | `"用户"` | `true` | `"待引导"` | `false` |
| 3 | `"不清楚"`（`UNCLEAR`） | `"填写"` | `"REEXTRACT_OR_ASK_REL_TIME"` | `"重新抽取（列表重新列项；相对时间无法比较的，不重试，直接请用户确认两者的先后）"` | `"用户"` | `true` | `"待引导"` | `false` |
| 4 | `"矛盾"`（`CONTRADICTION`） | `"填写"` | `"REEXTRACT_UNUSED_OR_REGENERATE"` | `"涉及的字段还没有被后面的字段用到的，只重新抽取这些字段；否则本实例重新生成"` | `"用户"` | `true` | `"待引导"` | `false` |
| 5 | `"遗漏"`（`OMISSION`） | `"填写"` | `"REGENERATE_INSTANCE"` | `"本实例重新生成"` | `"用户"` | `true` | `"待引导"` | `false` |
| 6 | `"未列全"`（`INCOMPLETE_LIST`） | `"填写"` | `"RELIST"` | `"重新列项"` | `"用户"` | `true` | `"待引导"` | `false` |
| 7 | `"定义失败"`（`DEFINITION_FAILED`） | `"填写"` | `"REDEFINE_AND_DIAGNOSE"` | `"带着失败原因重新定义；仍不通过就排查原因：素材原因转为缺失或矛盾直接交给用户，定义原因交给设计"` | `"设计"` | `true` | `"受阻"` | `false` |
| 8 | `"重复"`（`DUPLICATE`） | `"填写"` | `"RELIST_NO_MERGE"` | `"不合并，重新列项"` | `"设计"` | `true` | `"受阻"` | `false` |
| 9 | `"不收敛"`（`NON_CONVERGENT`） | `"填写"` | `"RELOCATE_OR_REDEFINE"` | `"重新定位出处或重新定义（超过上限的不重试）"` | `"设计"` | `true` | `"受阻"` | `false` |
| 10 | `"未归属"`（`UNASSIGNED`） | `"填写"` | `"BUBBLE_TO_PARENT"` | `"逐层交给上层，上层已经覆盖的就消去"` | `"设计"` | `false` | （省略） | `false` |
| 11 | `"派发不足"`（`UNDER_DISPATCHED`） | `"填写"` | `"ADOPT_AND_REPORT"` | `"回查核验通过后照常采用"` | `"设计"` | `false` | （省略） | `false` |
| 12 | `"版本不可用"`（`VERSION_UNAVAILABLE`） | `"链接"` | `"NONE"` | `"无自动处理"` | `"设计"` | `false` | （省略） | `false` |
| 13 | `"版本冲突"`（`VERSION_CONFLICT`） | `"链接"` | `"NONE"` | `"无自动处理"` | `"设计"` | `false` | （省略） | `false` |
| 14 | `"输入不匹配"`（`INPUT_MISMATCH`） | `"链接"` | `"NONE"` | `"无自动处理"` | `"前一环节"` | `false` | （省略） | `false` |

2. **`ProblemSnapshot` 固定键序与字段规范**：
   `["problem_id", "problem_no", "execution_id", "kind", "position_kind", "position", "candidate_sources"?, "found_at", "judgment", "cause_problem_id"?, "steps", "hand_to"?, "outcome"?]`
   - 枚举映射：`position_kind` 固定为 `"实例位置"`（`INSTANCE`）或 `"定义位置"`（`DEF`）；`hand_to` 映射为 `USER` ↔ `"用户"`、`DESIGN` ↔ `"设计"`、`UPSTREAM` ↔ `"前一环节"`；`outcome` 映射为 `RESOLVED_AUTO` ↔ `"已解决（自动）"`、`RESOLVED_USER` ↔ `"已解决（用户补充）"`、`MISSING_TEMP` ↔ `"暂缺"`、`CONVERTED` ↔ `"已转为其他问题"`、`HANDED_TO_DESIGN` ↔ `"已交给设计"`、`EXECUTION_NOT_STARTED` ↔ `"执行未开始"`；
   - `candidate_sources`：仅在 `position` 指向未带项标识的声明 `"列表"` 字段并传入非空素材位置数组时输出；
   - `found_at`：校验类固定键序 `["kind", "position", "check_text"?]`（`kind == "校验"`；`position` 须含 `#类型校验n` 或 `#字段标识符/字段校验n`，`def/core/…` 无版本且禁写 `check_text`，静态类型必带 `@版本` 且禁写 `check_text`，动态类型 `dyn/…` 必写非空白无控制字符允许含英文双引号的 `check_text`）；核验类固定键序 `["kind", "name"]`（`kind == "核验"`，`name` 取 14 项白名单之一：`"抽取查找"`、`"类型检查"`、`"列表项数检查"`、`"推断核验"`、`"回查核验"`、`"列全核验"`、`"还原检查"`、`"动态定义静态检查"`、`"动态定义链接检查"`、`"动态定义还原检查"`、`"求值类型检查"`、`"收敛核验"`、`"递归深度检查"`、`"链接校验"`）；
   - `judgment`：系统计算类固定键序 `["kind", "expression", "result"]`（`kind == "系统计算"`，`result` 取 `"不成立"` | `"不清楚"` | `"因空不成立"` | `"类型不相容"`）；判断类固定键序 `["kind", "conclusion", "evidence"?, "reason"]`（`kind == "判断"`）；
   - `steps[*]`：按 `step_no ASC`（`1..m`）排列（无步骤时为 `[]`），每项固定键序 `["step_no", "action", "result"]`；
   - 初始生命周期：链接期 3 种问题创建即自动设为各自配置的 `hand_to` 及 `outcome: "执行未开始"`；`"派发不足"` 创建即自动设为 `hand_to: "设计"`、`outcome: "已交给设计"`；其余 10 种填写期问题创建时省略 `hand_to` 与 `outcome`。
3. **`prob.resolve` 六种流转动作与 `run_field_state` / `run_field_value` 原子联动**：
   - 六种动作：① `"自动解决"`（未交出未完结 → `outcome = "已解决（自动）"`，`updated_fields: []`）；② `"转为其他问题"`（`kind == "定义失败"` 且未交出未完结 → `outcome = "已转为其他问题"`，`updated_fields: []`）；③ `"交给用户"`（配置 `hand_to == "用户"` 且未交出未完结 → `hand_to = "用户"` 且无 `outcome` 保持未结，原子将 `involved_fields` 置 `"待引导"`）；④ `"用户补充解决"`（当前 `hand_to == "用户"` 且未完结 → `outcome = "已解决（用户补充）"`，`updated_fields: []`）；⑤ `"记为暂缺"`（当前 `hand_to == "用户"` 且未完结 → `outcome = "暂缺"`，原子将 `involved_fields` 置 `"暂缺"` 并写入 `provided_by`、`provide_when`）；⑥ `"交给设计"`（配置 `hand_to == "设计"` 且未交出未完结 → `hand_to = "设计"`、`outcome = "已交给设计"`；`blocks_field == true` 时必传非空 `involved_fields` 并原子置 `"受阻"` 绑定 `blocked_by_problem: "pN"`，`blocks_field == false` 即 `"未归属"` 时禁传 `involved_fields` 且 `updated_fields: []`）；
   - `involved_fields` 两种粒度：粒度 A 为字段位置 `inst/.../f`（末段无 `[id]`），将该字段的 `run_field_state` 与该 `field_state_id` 下全部 `run_field_value` 行同步更新为目标状态；粒度 B 为已落地列表项位置 `inst/.../list_field[item_id]`（末段带 `[item_id]`），更新该列表项对应的 `run_field_value` 行后再按优先级 `'BLOCKED' > 'AWAITING_GUIDE' > 'MISSING_TEMP' > 'CONFIRMED' > 'PENDING'` 聚合该列表字段全部 `run_field_value` 行状态同步写回 `run_field_state`；`ok["updated_fields"]` 按 `(所属复合实例在 run_instance 中的 id ASC, field_seq ASC)` 升序输出，每条 `FieldStateSummary` 固定键序为 `["instance_id", "field", "position", "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?]`。

#### （九）`4.5` AI 调用框架与假 AI 脚本格式 `baton-fake-ai/1`（`TC-AI`）

1. **假 AI 脚本格式 `baton-fake-ai/1` 与 `ai.validate_script` 规范化输出**：
   - 顶层对象固定键序 `["format", "steps"]`（`format` 固定为 `"baton-fake-ai/1"`，`steps` 允许 `[]`）；
   - `steps[*]` 输入允许键与规范化输出固定键序 `["call_kind", "match"?, "times", "reply_json"? | "reply_raw"? | "throw_error"?]`：`call_kind` 取规范第六部分全部 17 种调用名称之一（生成类 7 种：`"抽取"`、`"选择"`、`"定位出处"`、`"列项"`、`"推断"`、`"动态定义"`、`"生成引导问题"`；判断类 10 种：`"字段校验（自然语言）"`、`"类型校验（自然语言）"`、`"推断核验"`、`"回查核验（归属）"`、`"列全核验"`、`"还原检查"`、`"动态定义的还原检查"`、`"定义失败的排查"`、`"收敛核验"`、`"影响范围判定"`）；`match` 可选非空对象，固定键序 `["field_name"?, "is_retry"?, "input_contains"?]`（`input_contains` 匹配未剥离实例标识的紧凑规范化真实 `input` JSON 子串）；`times` 输入可选正整数 `1..1000`（默认 `1`，规范化输出恒显式写出整数，`steps: []` 时 `step_count: 0, total_slots: 0`）；响应动作三选一（`reply_json` 为自身非 `null` 的任意 JSON 值，`reply_raw` 为长度 `>= 1` 字符串，`throw_error` 为普通文本）；当且仅当 `ai_cache` 未命中时按 `steps` 顺序消费首个剩余次数 `> 0` 且匹配的步骤，无匹配写失败日志并报 `FAKE_AI_NO_MATCH`。
2. **示例调用 `"抽取"` 固定输入与固定 JSON 输出契约**：
   - 固定输入 `input` 规范键序 `["materials", "field", "params", "prior_fields", "previous_problem"?]`：`materials` 为非空无 `\u0000` 非空白字符串数组；`field` 为 `{"name": 字段名称, "description": 字段描述, "type": {"base": "def/core/..."（6 种内置值类型之一）, "options"?: [规范字面量…], "options_ordered"?: bool, "min_value"?: 规范字面量, "max_value"?: 规范字面量}}`；`params` 与 `prior_fields` 为 `[{"name": 名称, "value": 字符串或字符串数组}, …]`（允许 `[]`）；`previous_problem` 可选为 `{"kind": 14种问题之一, "position": 实例位置, "found_at": 非空文本, "reason": 非空文本}`；
   - 固定 JSON 输出 `output`：模型原始回复须通过严格 JSON 解析（禁重复键、禁尾随字符，顶层为对象）；找到值分支键序固定为 `["found", "value", "quote"]`（`found === true`，`value` 非空白无控制字符字符串，`quote` 长度 `>= 1` 无 `\u0000` 字符串）；找不到分支键序固定为 `["found", "result"]`（`found === false` 且 `result === "没有"`）；任一不符记 `ai_call_log(FAILED, reply=原始回复)`、不写 `ai_cache`、返回 `AI_OUTPUT_INVALID`。
3. **去实例标识 SHA-256 指纹与 `ai_call_log` 五分支确定性落表规则**：
   - 去实例标识归一化：复制规范化键序后的 `input`，对 `previous_problem.position`、`previous_problem.found_at` 以及 `params[*].value`、`prior_fields[*].value`（字符串或字符串数组逐元素），凡整串符合 `lex.instance_position` 或 `dyn/` 定义位置的路径，机械抹除所有方括号内的 `[<id>]` 为 `[*]`，普通文本与静态 `def/…` 位置逐字保留；`execution_id` 与 `instance_position` 不进入指纹载荷；以紧凑 JSON（`separators=(",", ":")`, `ensure_ascii=False`）序列化 `OrderedDict([("call_kind", call_kind), ("prompt_version", prompt_version), ("model_instance", model_instance), ("input", normalized_input)])` 的 UTF-8 字节流取 64 位小写十六进制 SHA-256；
   - 默认值与落表：`model_instance` 默认 `"fake-default"`（不查 `ai_model_instance` 表，日志记 `provider_type = "fake-ai", model_id = "fake-script"`；显式非 `"fake-default"` 时查表核对存在与启用状态），`prompt_version` 默认 `"v1"`；调用期公共列固定写入 `prompt = "[baton-prompt/" + prompt_version + "] " + call_kind + "\n" + 紧凑规范化真实输入 JSON`，按 ① 未命中且合格（写 `ai_cache` + `ai_call_log(cache_hit=0, SUCCESS, reply=规范化输出)`）、② 命中缓存（不消费脚本、`ai_cache` 不变 + `ai_call_log(cache_hit=1, SUCCESS, reply=response_json)`）、③ 输出格式不合格（不写 `ai_cache` + `ai_call_log(cache_hit=0, FAILED, reply=原始回复, error_message='AI_OUTPUT_INVALID')`）、④ 脚本无匹配（不写 `ai_cache` + `ai_call_log(cache_hit=0, FAILED, reply=NULL, error_message='FAKE_AI_NO_MATCH')`）、⑤ 脚本抛错（不写 `ai_cache` + `ai_call_log(cache_hit=0, FAILED, reply=NULL, error_message=step.throw_error)`）五分支确定性持久化。

### 9. 最小抽取闭环（计划 5.1–5.8）

本小节的用例按实现步骤拆分为八组互不重叠的独立用例组，一个用例组只属于一步，共新增 `13` 个有状态能力，分别归属验证台第 7 层“运行单元”（`CapabilityLayer.RUNTIME_UNIT`，前缀 `unit`）与第 8 层“实例与环节”（`CapabilityLayer.INSTANCE_AND_STAGE`，前缀 `run`）：

#### （一）八个用例组与 `5.1`–`5.8` 步骤、建表边界及跨步演进约定

| 计划步骤 | 用例组文件路径 | `group` | `title` | `spec_version` | 验证台所属层 | 包含的全部 `capability`（共 `13` 个） | 新增 AI 调用契约 / 建表边界 | 参考实现模块 |
|---|---|---|---|---|---|---|---|---|
| `5.1` | `server/src/test/resources/lang/TC-RUN-EXEC.json` | `TC-RUN-EXEC` | `执行器骨架与字段依赖调度` | `"9.19"` | 第 8 层 `INSTANCE_AND_STAGE`（`8 实例与环节`） | `run.start_skeleton`、`run.resume_skeleton`、`run.get_state`（`3` 个） | 无 AI 调用、不建新表 | `reference_run.py` |
| `5.2` | `server/src/test/resources/lang/TC-RUN-VAL.json` | `TC-RUN-VAL` | `值字段抽取、选择、校验与重试` | `"9.19"` | 第 7 层 `RUNTIME_UNIT`（`7 运行单元`） | `unit.value_field`（`1` 个） | 新增 `"选择"`、`"字段校验（自然语言）"`；不建新表 | `reference_unit.py` |
| `5.3` | `server/src/test/resources/lang/TC-RUN-COMP.json` | `TC-RUN-COMP` | `复合字段定位出处、传参与进入下层` | `"9.19"` | 第 7 层 `RUNTIME_UNIT`（`7 运行单元`） | `unit.composite_field`（`1` 个） | 新增 `"定位出处"`；不建新表 | `reference_unit.py` |
| `5.4` | `server/src/test/resources/lang/TC-RUN-LIST.json` | `TC-RUN-LIST` | `列表列项、列全核验、重新列项与引用选择` | `"9.19"` | 第 7 层 `RUNTIME_UNIT`（`7 运行单元`） | `unit.list_field`、`unit.ref_field`（`2` 个） | 新增 `"列项"`、`"列全核验"`；不建新表 | `reference_unit.py` |
| `5.5` | `server/src/test/resources/lang/TC-RUN-CHK.json` | `TC-RUN-CHK` | `类型校验判定时机与未使用字段重抽` | `"9.19"` | 第 7 层 `RUNTIME_UNIT`（`7 运行单元`） | `unit.type_check`（`1` 个） | 新增 `"类型校验（自然语言）"`；不建新表 | `reference_unit.py` |
| `5.6` | `server/src/test/resources/lang/TC-RUN-REGEN.json` | `TC-RUN-REGEN` | `实例作废重新生成、依赖传播与缓存复用` | `"9.19"` | 第 7 层 `RUNTIME_UNIT`（`7 运行单元`） | `unit.regenerate`（`1` 个） | 复用已注册契约；不建新表 | `reference_unit.py` |
| `5.7` | `server/src/test/resources/lang/TC-RENDER.json` | `TC-RENDER` | `按值渲染（片段、为空写法、列表、引用与定义数据）` | `"9.19"` | 第 7 层 `RUNTIME_UNIT`（`7 运行单元`） | `unit.render`（`1` 个） | 纯只读渲染，无 AI 调用、不建新表 | `reference_render.py` |
| `5.8` | `server/src/test/resources/lang/TC-RUN-RECON.json` | `TC-RUN-RECON` | `还原检查、未归属汇总与单环节最小抽取闭环` | `"9.19"` | 第 7 层 `RUNTIME_UNIT` + 第 8 层 `INSTANCE_AND_STAGE` | `unit.reconstruct`（第 7 层）、`run.execute`、`run.resume`（第 8 层）（`3` 个） | 新增 `"还原检查"`；新建 `run_unassigned` 表 | `reference_unit.py`、`reference_run.py` |

跨步渐进演进无死锁隔离规则与前后向兼容边界：

1. **`5.1` 执行器骨架独立验收且后续零漂移**：
   - 验证台 `5.1` 的 `run.start_skeleton` 与 `run.resume_skeleton` 向同一个核心调度器 `ExecutionEngine` 注入由确定性骨架步骤脚本 `baton-step-script/1` 驱动的 `StepScriptDriver`（不访问 `ai_cache`、`ai_call_log`、`run_unassigned`），测透 `baton-plan/1` 快照读取、执行生命周期流转、`S4` `field_order` 逐字段推进、三类 `dependencies`（`传参`、`引用`、`动态类型` 及跨子实例路径如 `{team.members}`）依赖阻塞闭包、下层含未结问题或待处理字段时祖先保持 `"处理中"` 以及中断恢复推进；
   - `5.1` 骨架能力永久保持固定骨架结束判定口径：整棵活跃实例树全部字段 `"已确认"` 时流转为 `已结束 / 完成`；存在任何未结问题（含 `"待引导"` 或 `"受阻"`）或存在 `"待处理"` 字段时保持 `执行中`，不受后续 `6.4` 在正式执行器上引入“无待引导且有受阻判 `已结束 / 未完成`”的影响；完整串联 `5.1`–`5.8` 全部真实 AI 处理器的端到端单环节执行能力 `run.execute` 与 `run.resume` 归属拼齐闭环的 `5.8`（`TC-RUN-RECON.json`）注册验收。
2. **`5.2`–`5.6` 第 7 层运行单元正交隔离**：
   - `5.2`（`unit.value_field`）、`5.3`（`unit.composite_field`）、`5.4`（`unit.list_field`、`unit.ref_field`）、`5.5`（`unit.type_check`）、`5.6`（`unit.regenerate`）均未执行规范 `五、16` 要求的 `"还原检查"`，目标实例与新建下层 `child_instance` / `child_instances` 的 `<InstanceSnapshot>.status` **一律保持 `"处理中"`（绝不新置为 `"已完成"`）**；
   - 进入子实例时的递归字段推进范围永久固定：
     - `5.3` `unit.composite_field(enter_child=true)` 进入子实例按 `S4` 顺序**仅递归推进 `5.2` 单值内置值字段与 `5.3` 单值静态复合字段**（子类型若含 `列表`、`引用`、`定义`、`动态` 字段或依赖未解锁字段一律跳过并保持 `"待处理"`，不调用 `5.5` 与 `5.8`）；
     - `5.4` `unit.list_field(enter_children=true)` 进入静态复合列表子实例按 `S4` 顺序**仅递归推进 `5.2`–`5.4` 静态字段**（单值/列表内置值字段、单值/列表静态复合字段、单值/列表引用字段；子类型若含 `定义`、`动态` 字段或依赖未解锁字段一律跳过并保持 `"待处理"`，不调用 `5.5` 与 `5.8`）；
     - `5.5` `unit.type_check` 固定验收 `5.5` 的单元契约（矛盾涉及字段均为无已处理下游消费者的单值值/引用字段时局部重抽 `1` 次，其余情况交给用户），`5.6` 合入时不改 `unit.type_check`，而在 `5.6` `unit.regenerate(trigger="类型校验矛盾")` 与第 8 层 `ExecutionEngine` 中接通“其余情况 → 本实例重新生成”；
     - `5.6` `unit.regenerate` 递归推进 `5.2`–`5.4` 静态字段与 `5.5` 类型校验（`定义`/`动态` 字段保持 `"待处理"`，不调 `5.8` 还原检查，不读写 `run_unassigned`），且**不将任何实例置为 `"已完成"`**——新建起点子树 `C'`（及依赖传播新建的子实例）与不重建的活跃上层祖先链 `P`（若此前为 `"已完成"` 则切回 `"处理中"` 原位换绑）在 `unit.regenerate` 返回时统一保持 `"处理中"`（留待 `5.8` 终态还原检查完结；不在本次重建祖先链上的已完成兄弟子实例保持 `"已完成"` 不变）。
3. **与阶段 `4` 及阶段 `6`（`6.1`、`6.4`）的前后向兼容边界**：
   - 阶段 `4` 后向兼容：`prob.table_config` 继续绑定空处理器注册表以保持 `TC-PROB.json` 中 `handler_registered: false` 不变；向 AI 契约注册表增量注册阶段 5 的 `7` 种规范调用后，`TC-AI.json`（未支持反例仅使用不在 `17` 种规范清单内的 `"自由聊天"` 与 `"全文翻译"`）零改动通过；
   - `6.1` 缺失回查/推断前向兼容：单值值字段与单值复合字段在素材中找不到的 `"缺失"` 仅在 `5.2` `unit.value_field` 与 `5.3` `unit.composite_field` 第 7 层基础单元中核验（`6.1` 新增独立回查推断单元并在第 8 层接通值缺失的 `缺失 → 回查 → 推断 → 用户`，不改 `5.2`/`5.3` 基础单元）；阶段 5 第 8 层 `TC-RUN-RECON.json` 的端到端待引导用例统一通过 `"不清楚"`、`"矛盾"`、`"遗漏"`、`"未列全"`（以及列表项数 `< min_items` 的列表 `"缺失"`——列表缺失默认处理固定为重新列项，不走回查与推断）触发；
   - `6.4` 结束判定前向兼容：第 8 层 `run.execute` / `run.resume` 在阶段 5 当整棵活跃实例树无任何未结问题（`"待引导"`、`"受阻"`）、无 `"待处理"` 且无 `"暂缺"` 时流转为 `已结束 / 完成`，存在 `"待引导"` 时保持 `执行中`；`5.8` 第 8 层用例不构造“无 `'待引导'`、仅有 `'受阻'`”的结束态断言（列表 `"重复"` → `"受阻"` 在 `5.4` `unit.list_field` 与 `5.1` 骨架能力中完整验收），与 `6.4` 零冲突。

#### （二）步骤 `5.8` 新增运行表 `run_unassigned` 精确 DDL 与职责分工

步骤 `5.1`–`5.7` 不新增任何数据库表，完全复用 `V5`–`V12` 已建表；步骤 `5.8` 新增唯一一张运行表 `run_unassigned`（遵循 `docs/design/db-schema.md` 原则 `R1`、`R3`、`R7` 及第 7、8 小节统一 DDL 约定，同时兼容 MySQL 8 InnoDB 与 H2 `MODE=MySQL;DATABASE_TO_LOWER=TRUE`）：

1. **步骤 `5.8` 建表：`run_unassigned`（未归属素材片段与汇总消去表）**

```sql
CREATE TABLE run_unassigned (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    instance_id BIGINT NOT NULL COMMENT '产生该未归属片段的实例(run_instance.id)',
    seq INT NOT NULL COMMENT '在本实例未归属清单中的顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '指向素材文档(run_material_doc.id)',
    start_pos INT NOT NULL COMMENT '片段起始字符码点序号(>=1)',
    end_pos INT NOT NULL COMMENT '片段结束字符码点序号(>=start_pos)',
    status VARCHAR(16) NOT NULL COMMENT '汇总状态(五、14): PENDING 待汇总 | ELIMINATED 已消去 | REPORTED 已上报',
    eliminated TINYINT NOT NULL DEFAULT 0 COMMENT '是否已在向上汇总时被上层覆盖消去: 0未消去, 1已消去',
    eliminated_by_instance_id BIGINT NULL COMMENT '消去该片段的上层实例(run_instance.id)；仅 status=ELIMINATED 非空',
    eliminated_by_field_ident VARCHAR(64) NULL COMMENT '消去该片段的上层已确认字段标识符；仅 status=ELIMINATED 非空',
    reported_problem_id BIGINT NULL COMMENT '到根实例未消去时生成的未归属问题(run_problem.id)；仅 status=REPORTED 非空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_unassigned_inst_seq UNIQUE (instance_id, seq),
    CONSTRAINT uk_run_unassigned_problem UNIQUE (reported_problem_id),
    CONSTRAINT fk_run_unassigned_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_unassigned_instance FOREIGN KEY (instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_unassigned_doc FOREIGN KEY (material_doc_id) REFERENCES run_material_doc (id),
    CONSTRAINT fk_run_unassigned_elim_instance FOREIGN KEY (eliminated_by_instance_id) REFERENCES run_instance (id),
    CONSTRAINT fk_run_unassigned_problem FOREIGN KEY (reported_problem_id) REFERENCES run_problem (id),
    CONSTRAINT chk_run_unassigned_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_unassigned_range CHECK (start_pos >= 1 AND end_pos >= start_pos),
    CONSTRAINT chk_run_unassigned_status CHECK (
        (status = 'PENDING' AND eliminated = 0
            AND eliminated_by_instance_id IS NULL AND eliminated_by_field_ident IS NULL AND reported_problem_id IS NULL)
        OR (status = 'ELIMINATED' AND eliminated = 1
            AND eliminated_by_instance_id IS NOT NULL AND eliminated_by_field_ident IS NOT NULL AND reported_problem_id IS NULL)
        OR (status = 'REPORTED' AND eliminated = 0
            AND eliminated_by_instance_id IS NULL AND eliminated_by_field_ident IS NULL AND reported_problem_id IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='还原检查发现的未归属素材片段及逐层向上汇总消去记录(一、3，五、14，R1，R3，R7)';
```

- **数据库保证与程序保证分工（`5.8`）**：
  - 数据库保证：同一实例内未归属片段 `seq` 唯一且 `>= 1`（`uk_run_unassigned_inst_seq`、`chk_run_unassigned_seq`）；每条已上报记录关联唯一问题（`uk_run_unassigned_problem`）；字符区间 `1 <= start_pos <= end_pos`（`chk_run_unassigned_range`）；`PENDING`、`ELIMINATED`、`REPORTED` 三种状态与 `eliminated`、`eliminated_by_instance_id`、`eliminated_by_field_ident`、`reported_problem_id` 严格互斥完备且非空分支均显式带 `IS NOT NULL`（`chk_run_unassigned_status`）；全部外键存在且无级联删除。
  - 程序保证：同一 `instance_id` 下 `seq` 从 `1` 连续递增；`instance_id`、`material_doc_id`、`eliminated_by_instance_id`、`reported_problem_id` 均归属同一 `execution_id`；`end_pos <= run_material_doc.char_count`；`ELIMINATED` 时 `eliminated_by_instance_id` 是 `instance_id` 的严格祖先复合实例，且 `eliminated_by_field_ident` 是该祖先实例类型中已声明、处于 `"已确认"` 状态且**不是**派发 `instance_id` 所在子树的那条直接复合字段；`REPORTED` 时 `reported_problem_id` 指向 `kind = 'UNASSIGNED'`、`hand_to = 'DESIGN'`、`outcome = 'HANDED_TO_DESIGN'` 的问题记录；**首轮 `"还原检查"` 若因非空 `omitted` 触发本实例重新生成，首轮同时返回的 `unassigned` 绝不写入 `run_unassigned`（仅在不触发重生成的终态轮次才将当轮 `unassigned` 写入 `run_unassigned` 并向上汇总或上报）**；后续上层触发重新生成将旧下层实例置 `voided = 1` 时已落表的历史 `run_unassigned` 行只增不删（`R7`），向上汇总仅扫描 `voided = 0` 的活跃实例记录；`reference_unit.py` 从本小节的 SQL 代码块机械提取 `VARCHAR(N)` 列宽。

#### （三）三层隔离前置 `state`、`export_state()` 快照切片与 `verify_post_state` 机械比对规则

阶段 5 全部 `13` 个能力均为有状态能力（支持可选 `"state"` 键；不合规前置状态一律抛 `CaseStateError`），按能力族严格隔离前置 `state` 允许键与 `export_state()` 导出快照键集合（`state.executions[*].plan` 在 `"已就绪"`、`"执行中"`、`"已结束"` 态下均为可选，以便第 `3` 层真实构造 `PLAN_NOT_FOUND` 单点反例；**跨表前置一致性硬约束**：当 `state.executions[*].status` 为 `"已创建"` 或 `"已就绪"` 时，`state.instances` 与第 C 级 `state.unassigned` 中严禁存在归属该 `execution_id` 的任何运行期记录，违者抛 `CaseStateError`）：

| 运行态分级 | 绑定能力 | 允许的前置 `state` 键集合 | `export_state()` 固定输出键序 |
|---|---|---|---|
| **第 A 级：`ProbRuntime`**（`V5`–`V11`） | `5.1`：`run.start_skeleton`、`run.resume_skeleton`、`run.get_state`<br>`5.7`：`unit.render` | `{"finalized", "designs", "allocated_ids", "executions", "material_docs", "instances", "problems"}` | `["library", "allocated_ids", "executions", "material_docs", "instances", "problems"]` |
| **第 B 级：`UnitAiRuntime`**（`V5`–`V12`） | `5.2`：`unit.value_field`<br>`5.3`：`unit.composite_field`<br>`5.4`：`unit.list_field`、`unit.ref_field`<br>`5.5`：`unit.type_check`<br>`5.6`：`unit.regenerate` | 第 A 级 `+ {"model_instances", "ai_cache", "ai_call_logs"}` | `["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "model_instances", "ai_cache", "ai_call_logs"]` |
| **第 C 级：`ReconRuntime`**（`V5`–`V13`） | `5.8`：`unit.reconstruct`、`run.execute`、`run.resume` | 第 B 级 `+ {"unassigned"}` | `["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "unassigned", "model_instances", "ai_cache", "ai_call_logs"]` |

- **`unassigned` 快照结构（仅第 C 级）**：
  - 前置 `state.unassigned[*]` 允许键：`["instance_id", "seq"?, "position", "status", "eliminated_by_instance_id"?, "eliminated_by_field"?, "reported_problem_id"?]`（`status` 取 `"待汇总"` ↔ `PENDING` | `"已消去"` ↔ `ELIMINATED` | `"已上报"` ↔ `REPORTED`；`position` 为带 `起~止` 的有效片段素材位置 `"src/dN/a~b"`，在本执行 `material_docs` 中存在且不越界；同一 `instance_id` 下记录按从 `1` 连续递增顺序排列，`seq` 若给须等于该连续序号；`"待汇总"` 禁写后三键，`"已消去"` 必写同执行严格祖先复合实例 `eliminated_by_instance_id` 与该祖先已声明、`"已确认"` 且非派发当前子树直接复合字段的 `eliminated_by_field` 并禁写 `reported_problem_id`，`"已上报"` 必写同执行 `kind == "未归属"`、`hand_to == "设计"`、`outcome == "已交给设计"` 且跨数组不重复引用的 `reported_problem_id` 并禁写消去键）；
  - `export_state()["unassigned"][*]` 按 `run_unassigned.id ASC` 排列，固定键序：`["instance_id", "seq", "position", "status", "eliminated", "eliminated_by_instance_id"?, "eliminated_by_field"?, "reported_problem_id"?]`（`eliminated` 为布尔值）。
- **`verify_post_state` 十项强不变量机械比对规则**：
  1. **只读配置守恒**：`after["library"] == before["library"]` 恒成立；第 B/C 级 `after["model_instances"] == before["model_instances"]` 恒成立；
  2. **只读能力与前置/脚本报错零副作用**：`run.get_state`、`unit.render`，以及除调用期 AI 三类错误（`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`）外的一切 `{"error": ...}` 返回（含第 `0`–`2` 层参数错误、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ENTRY_PARAMS_UNBOUND`、`ROOT_INSTANCE_NOT_FOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`INSTANCE_NOT_FOUND`、`INSTANCE_ALREADY_VOIDED`、`INSTANCE_IMMUTABLE`、`FIELD_*`、`CHECK_NOT_DECLARED`、`PROBLEM_NOT_FOUND`、`DEPENDENCY_NOT_READY`、`INSTANCE_MATERIAL_EMPTY`、`STEP_SCRIPT_NO_MATCH`、`STORAGE_CONFLICT`、`MODEL_INSTANCE_*`），严格核对 **`after == before`**（零 `run_ident` 消耗、零脏写）；
  3. **单调追加与不可篡改守恒（`R1`、`R4`、`R7`、`G3`）**：`before["allocated_ids"]` 为 `after["allocated_ids"]` 前缀且新增标识互不重复；第 7 层 `unit.*` 恒有 `after["executions"] == before["executions"]` 且 `after["material_docs"] == before["material_docs"]`；既有 `material_docs`、`ai_cache`、`ai_call_logs` 与既有 `problems` 固定属性只增不删不改；新增 `cache_hit == false and status == "SUCCESS"` 日志必在 `after["ai_cache"]` 存在同指纹且已通过跨输入校验与 `src.locate_quote` 引文唯一定位校验的条目；新增 `cache_hit == false and status == "FAILED"` 日志（含跨输入校验或 `src.locate_quote` 引文定位失败触发的 `AI_OUTPUT_INVALID`）必不向 `ai_cache` 新增条目（`cache_hit == true` 命中既有缓存但在当前素材范围 `src.locate_quote` 失败时，`ai_cache` 保持不变，新增 `1` 条 `cache_hit == true, status == "FAILED", error_message == "AI_OUTPUT_INVALID"` 日志）；
  4. **`G4` 不可变与作废留痕守恒**：`before["instances"]` 中已 `voided == true` 的实例在 `after["instances"]` 中逐字不变；已 `status == "已完成"` 且不在本次重新生成祖先链上的实例在 `after["instances"]` 中逐字不变；本次重新生成新置为 `voided == true` 的全部节点统一使用固定无双引号 `void_reason` 模板且 `voided_by` 统一指向本次新建的源头实例 `ident`（列表项重生成按“先作废旧项子树释放 `active_marker` 槽位 → 插入同 `item_seq` 新存活项 → 统一回填 `voided_by_instance_id`”顺序落表）；
  5. **`G1` 未落地列表零脏项**：`after["instances"]` 中未确认落地的列表字段（因 `"重复"` 受阻或 `"未列全"`/`"缺失"`/`"不清楚"` 待引导或 `"待处理"`）其 `items` 必为 `[]`；
  6. **`G2` 零作废引用与零作废子绑定**：`after["instances"]` 中所有 `voided == false` 实例的活跃 `REF`（含链式引用全链路）与 `COMPOSITE` `child_instance_id` 所指向的目标节点均存在且 `voided == false`；
  7. **实例完成与祖先联动守恒（规范 `五、16`）**：`5.2`–`5.7` 的第 7 层单元均不将任何实例新置为 `"已完成"`（`5.6` `unit.regenerate` 中新建子树与切回 `"处理中"` 的活跃祖先链均保持 `"处理中"`）；本次新变为 `status == "已完成"` 的活跃实例自身无 `"待处理"` / `"待引导"` / `"受阻"` / `"暂缺"` 字段、在 `5.8` 中本实例无尚未判定的暂缓 `field_check` 与暂缓 `type_check` 且已完成终态还原检查，并且其全部活跃 `COMPOSITE` 子实例亦均为 `"已完成"`；任何子实例含未结问题、含尚未判定的暂缓校验或处于 `"处理中"` 时，其各级上层祖先必保持 `"处理中"`；
  8. **执行状态机对齐**：第 8 层能力返回 `ok` 时，`after["executions"]` 目标记录与 `ok["execution"]` 逐字一致；流转为 `"已结束"` / `"完成"` 当且仅当活跃根实例为 `"已完成"` 且本执行无未结问题（即不存在未赋值 `outcome` 且未被同执行后续 `cause_problem_id` 问题接替的问题记录）；
  9. **输出与库表同源一致**：`ok` 中返回的 `instance` 与 `after["instances"]` 对应实例记录逐字相等；第 8 层 `run.*` 与 `unit.regenerate` 的 `ok["instances"]`、`ok["problems"]` 及 `unit.reconstruct`、`run.execute`、`run.resume` 的 `ok["unassigned"]` 分别与 `after` 导出快照中按目标 `execution_id` 过滤后的对应完整列表逐字相等；单实例第 7 层单元（`unit.value_field`、`unit.composite_field`、`unit.list_field`、`unit.ref_field`、`unit.type_check`、`unit.reconstruct`）的 `ok["problems"]` 与 `after["problems"]` 中该执行在本次调用新增的问题切片逐字相等；
  10. **未归属收敛完整（`5.8`）**：在根树无 `"待处理"` 字段（未暂缓还原检查）的 `run.execute` / `run.resume` 正常返回后，所有活跃实例产生的 `after["unassigned"]` 记录状态均收敛为 `"已消去"` 或 `"已上报"`（无悬空 `"待汇总"`）。

#### （四）值绑定统一确定性编码与阶段 5 新增 `7` 种 AI 调用契约

1. **运行态字段与依据参数值绑定的统一确定性编码**（用于 `"抽取"` 的 `params`、`prior_fields`，`"字段校验（自然语言）"` 的 `current`、`bindings`，以及 `"类型校验（自然语言）"` 的 `bindings`；跨实例不含随机或实例标识）：
   - **有值内置值类型单值**：取 `literal_value` 原串（`def/core/text` 为不带外层英文双引号的纯文本，其余 5 种内置值类型为规范字面量字符串；若路径取到定义数据中的 `def/core/type_ref`，取其存储的 `literal_value` 类型名字符串）；
   - **已确认无值的可选单值**（可选值字段、可选复合字段、可选引用字段已确认为无值，或传入为空值的可选依据参数）：固定编码为字符串 `"（空）"`；
   - **有值复合单值**：取子实例按 `5.7` 顶层渲染规则组装出的**完整句子字符串（保留末尾句末标点）**；
   - **有值引用单值**：沿引用链追到最终被引用列表项，按上述单值规则编码（值列表项取 `literal_value`，复合列表项取子实例顶层完整渲染句并保留句末标点）；
   - **列表值（值列表、复合列表、引用列表字段或列表参数）**：按 `item_seq = 1..k` 逐项按上述单值规则编码为字符串数组 `[item_1_str, …]`（已确认 `0` 项空列表编码为 `[]`）。
2. **`"抽取"`、`"选择"` 与自然语言校验的输入构造及跨输入输出契约细则**：
   - **`"抽取"` 的 `params` 与 `prior_fields` 过滤、排序及值列表逐项抽取口径**：
     - `input.params`：按本类型定义 `params` 声明顺序扫描（无参数或无完结就绪参数时为 `[]`），**仅收录已满足“参数值完结就绪”（`is_param_value_ready == true`）的依据参数**，`name` 取参数声明的中文 `name`，`value` 按上述统一编码规则编码（**当按引用列表参数 `ref_list` 含未满足 `is_composite_subtree_data_ready` 的未完结复合列表项时直接过滤跳过，绝不编入 `"（待补：…）"` 或 `"（空）"`**；已完结可选按值参数为空时编为 `"（空）"`）；
     - `input.prior_fields`：按本类型 `S4` 字段顺序扫描排在当前字段之前的声明字段，**仅收录已满足“字段值完结就绪”（`is_field_value_ready == true`：字段自身 `status == "已确认"`，且若为复合单值/复合列表/指向复合项的引用则所涉复合子实例整棵子树全部字段均已 `"已确认"`）的前序字段**，`name` 取字段声明的中文 `name`；**未确认（`"待处理"`、`"待引导"`、`"受阻"`、`"暂缺"`）或下层含未完结子孙的前序字段一律直接过滤跳过，绝不编入 `"（空）"`**（仅自身已确认为无值的可选字段才编入 `"（空）"`）；
     - 值类型列表逐项 `"抽取"` 时：第 `i` 项（出处 `pos_i`）的 `materials` 仅传 `[slice_text(pos_i)]`，`field` 取该列表字段的中文 `name`、`description` 与元素值类型规格，`params` 取本实例 `params`，`prior_fields` 取本实例中排在该列表字段之前的已确认完结前序字段（不含本列表字段此前第 `1..(i-1)` 项的当轮临时值，亦不带 `previous_problem`）。
   - **`"选择"` 的值选择与引用选择 `options` 编码规则**：
     - `input.options` 严禁混装字符串与对象（混装或元素重复在第 `2` 层报 `FORMAT_VALUE_INVALID`）；
     - 值选择：若字段存在符合规范 `五、8` 的枚举集合字段校验 `{本字段} 属于 {集合}`（含仅加外层括号的写法），取首条此类校验中集合字面量的元素声明顺序编码为字符串数组——`def/core/text` 剥去表达式文本字面量外层英文双引号传纯文本字符串（如 `{"研发", "测试"}` → `["研发", "测试"]`），其余 5 种内置值类型按规范标准字面量字符串编码；否则布尔类型 `def/core/boolean` 固定为 `["是", "否"]`；
     - 引用选择：按被引用目标列表已落地项顺序 `1..m` 编码为 `[{"key": "1", "label": <单条展示文本>}, …]`，其中 `label` 对值列表项取字面量渲染文本，对复合列表项取该子实例按 `5.7` 顶层组装出的**完整渲染句（原样保留句末标点，不剥离句末点号，直接参与 SHA-256 指纹计算）**（链式引用追到底取最终列表项渲染文本）。
   - **`"字段校验（自然语言）"` 与 `"类型校验（自然语言）"` 的 `bindings[*]`、`sentence` 与指纹去标识规则**：
     - `sentence` 取值：`"定位出处"`（`target_type.sentence`）、`"列项"`（复合元素 `element_type.sentence`）与 `"类型校验（自然语言）"`（`input.sentence`）统一取复合类型定义中的**原始 `sentence` 定义句模板文本**（第 `2` 层契约校验 `syntax.template(sentence)` 通过且槽位无重复；`"类型校验（自然语言）"` 额外要求 `sentence` 至少含 `1` 个字段槽位）；
     - `bindings[*]` 构造：扫描 `check_text` 中成对花括号 `{...}` 内的规范名字路径（匹配 `NAME_OK = ^\$?[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)*$`），按**首次出现顺序去重**生成 `bindings[*]`（`"类型校验（自然语言）"` 若 `check_text` 未写任何 `{...}`，则按 `S4` 顺序传入本实例全部声明字段）：
       - `{字段}`：`ref` 为字段标识符 `"<f>"`，`name` 为本类型中该字段声明的中文 `name`，`value` 按统一值编码；
       - `{$参数}`：`ref` 为带 `$` 的参数标识符 `"$<p>"`，`name` 为本类型中该参数声明的中文 `name`，`value` 按统一值编码；
       - 多段路径 `{a.b}` / `{$p.b}`（一般地 `{seg_0.seg_1...seg_k}`）：`ref` 为点分标识符路径 `"a.b"` / `"$p.b"`（与花括号内原文一致），`name` 为沿类型定义逐段取各段声明中文 `name` 以 `"."` 连接的路径显示名（如 `"团队.负责人"`），`value` 为沿路径取值后的统一值编码（途中经过已确认无值的空可选复合/空可选引用时：终点声明为 `"列表"` 编码为 `[]`，否则编码为 `"（空）"`）；
       - `{本字段}`（在 `"字段校验（自然语言）"` 的 `check_text` 中写出单段 `{self_field}`）：`ref` 固定为本字段标识符 `"<self_field>"`（含复合字段进入子实例前尚无子实例时亦固定为 `"<self_field>"`），`name` 为本字段中文 `name`；`value` 在值/引用字段上取当前待校验值（`"整体"` 取各项值数组 `[v_1, …]`），在复合字段进入下层子实例前尚无子实例时取当轮定位出的原文引文 `quote`（`"整体"` 取当轮列出的引文数组 `[quote_1, …]`，`0` 项为 `[]`），在复合子实例已完结落地后执行的延后自然语言 `field_check` 中取该子实例按 `5.7` 顶层渲染的完整句子保留句末标点（`"整体"` 取各完结子实例顶层完整渲染句数组 `[rendered_1, …]`，`0` 项为 `[]`；此时 `{本字段.子字段}` 从对应已完结子实例——`"本身"` 取单值子实例、`"每项"` 取第 `i` 个子实例——按统一值编码取值）；
     - 指纹去实例标识归一化（`strip_instance_ids_for_fingerprint`）：`bindings[*].ref` 契约严格限定为匹配 `NAME_OK` 的标识符路径（对其执行去位置标识恒等不变）；对 `"字段校验（自然语言）"` 的 `current.value`（及 `"整体"` 的 `current.items[*].value`）与两类自然语言校验的 `bindings[*].value`（字符串或字符串数组逐元素）统一执行去位置标识（整串符合 `lex.instance_position` 或 `dyn/` 定义位置时将 `[<id>]` 抹为 `[*]`，普通业务文本与 `quote` 原字保留）。
   - **跨输入输出契约校验同源与可选引文预校验钩子**：所有依赖 `canonical_input` 的输出合法性约束统一内聚在 `validate_and_canonicalize_call_output(call_kind, raw_reply_text, canonical_input)` 中，在第 6 层（`ai.call`、`ai.call_sequence`、`state.ai_cache` 预置校验）与第 7/8 层同源执行；编程式调用入口提供可选输出后置校验钩子（第 6 层传空钩子，第 7/8 层注入 `src.locate_quote` 引文唯一定位校验）。
3. **阶段 5 新增 `7` 种 AI 调用契约总表**（连同 `4.5` `"抽取"` 共 `8` 种，提示词版本默认均为 `"v1"`；输入不合契约在第 `2` 层报 `FORMAT_VALUE_INVALID`，模型回复不合严格 JSON 或输出白名单［含跨输入约束］在调用期记 `FAILED` 日志、不入 `ai_cache`、报 `AI_OUTPUT_INVALID`）：

| 序号 | `call_kind`（引入步） | `input` 固定规范键序与字段约束 | `output` 固定规范键序与白名单分支（含跨输入校验） | 指纹去实例标识（`[<id>] -> [*]`）作用字段 |
|---:|---|---|---|---|
| 1 | `"选择"`（`5.2`、`5.4`） | `["materials", "field", "options", "previous_problem"?]`<br>• `materials`：非空有效正文字符串数组<br>• `field`：`["name", "description"]`（普通文本）<br>• `options`：非空数组，严禁混装；值选择为互不重复非空白无控制字符字符串数组；引用选择为按目标列表 `1..m` 排列的对象数组 `[{"key": "1", "label": 完整渲染句保留句末标点}, …]`（`key` 互不重复，不含实例 `ident`）<br>• `previous_problem`（可选）：`["kind", "position", "found_at", "reason"]` | • 选中分支：`["found", "selected", "quote"]`（`found === true`，`selected` 非空白无控制字符字符串，`quote` 长度 `>= 1` 无 `\u0000`；**跨输入校验**：值选择时 `selected` 必须属于 `input.options`，引用选择时 `selected` 必须属于 `input.options[*].key`）<br>• 无法选择分支：`["found", "result"]`（`found === false, result === "没有"`） | `previous_problem.position`、`previous_problem.found_at` |
| 2 | `"定位出处"`（`5.3`） | `["materials", "field", "target_type", "previous_problem"?]`<br>• `materials`：非空有效正文字符串数组<br>• `field`：`["name", "description"?]`（按 `S5` 复合字段可省略 `description`）<br>• `target_type`：`["name", "description"?, "sentence"]`（`sentence` 取类型定义原始 `sentence` 模板文本，满足 `syntax.template` 且槽位不重复）<br>• `previous_problem`（可选）：同 `"选择"` | • 找到分支：`["found", "quote"]`（`found === true`，`quote` 长度 `>= 1` 无 `\u0000`）<br>• 未找到分支：`["found", "result"]`（`found === false, result === "没有"`） | `previous_problem.position`、`previous_problem.found_at` |
| 3 | `"列项"`（`5.4`，含重新列项） | `["materials", "field", "element_type", "previous_problem"?]`<br>• `materials`：非空有效正文字符串数组<br>• `field`：`["name", "description"?]`<br>• `element_type`：`["name", "description"?, "sentence"?]`（内置值类型省略 `sentence`；复合类型必写原始 `sentence` 模板文本且满足 `syntax.template`、槽位不重复；引用列表取被引用目标最终元素类型）<br>• `previous_problem`（可选）：`["kind", "position", "candidate_sources"?, "found_at", "reason"]`（`candidate_sources` 可选非空素材位置数组） | `["items"]`<br>• `items`：数组（允许 `[]` 表示 `0` 项）；非空时每项固定键序 `["quote"]`（长度 `>= 1` 无 `\u0000`） | `previous_problem.position`、`previous_problem.found_at` |
| 4 | `"列全核验"`（`5.4`） | `["materials", "field", "items"]`<br>• `materials`：非空有效正文字符串数组<br>• `field`：`["name", "description"?]`<br>• `items`：数组（`0` 项时为 `[]`），每项 `["index", "quote"]`（`index` 从 `1` 连续递增） | `["complete", "missing_items"?, "explicit_more_quote"?, "has_duplicate", "duplicate_groups"?, "reason"]`<br>• `complete === true` 时禁写 `missing_items` / `explicit_more_quote`；`complete === false` 时两者至少写一（`missing_items[*]` 为 `["description", "quote"]` 非空数组，`description` 为合法普通文本）<br>• `has_duplicate === false` 时禁写 `duplicate_groups`；`true` 时必写非空数组，每组为长度 `>= 2` 严格升序正整数数组且组间不重复，**跨输入校验**：所有序号必须属于 `1..len(input.items)`<br>• `reason`：合法普通文本（无英文双引号、无控制字符） | 无实例标识字段，深拷贝原样参与指纹 |
| 5 | `"字段校验（自然语言）"`（`5.2`–`5.4`） | `["field", "scope", "check_text", "current", "bindings"]`<br>• `field`：`["name", "description"?]`<br>• `scope`：`"本身"` \| `"每项"` \| `"整体"`<br>• `check_text`：校验原文（允许英文双引号）<br>• `current`：`scope` 为 `"本身"`/`"每项"` 时为 `["value"?, "quote"]`（仅复合字段进入子实例前尚无子实例时省略 `value`；复合子实例已完结落地后写出 `value`，取该子实例按 `5.7` 顶层渲染的完整句子保留句末标点）；`scope` 为 `"整体"` 时为 `{"items": [{"value"?, "quote"}, …]}`（`0` 项允许 `[]`）<br>• `bindings`：按 `{名字}` 首次出现序去重的数组（无则 `[]`），每项 `["ref", "name", "value"]`（`ref` 匹配 `NAME_OK` 且互不重复） | `["conclusion", "evidence_quotes", "reason"]`<br>• `conclusion`：`"是"` \| `"否"`<br>• `evidence_quotes`：字符串数组（允许 `[]`，每项长度 `>= 1` 无 `\u0000`）<br>• `reason`：合法普通文本（无英文双引号、无控制字符） | `current.value` / `current.items[*].value`、`bindings[*].ref`、`bindings[*].value`（字符串或字符串数组逐元素） |
| 6 | `"类型校验（自然语言）"`（`5.5`） | `["sentence", "check_text", "bindings"]`<br>• `sentence`：原始定义句模板文本（满足 `syntax.template`、槽位不重复且至少含 `1` 个字段槽位）；`check_text`：校验原文（允许英文双引号）<br>• `bindings`：非空数组，每项 `["ref", "name", "value"]`（`ref` 匹配 `NAME_OK` 且互不重复；写了 `{名字}` 时按首次出现序去重，未写任何 `{名字}` 时按 `S4` 顺序传本实例全部声明字段） | • 通过分支：`["conclusion", "reason"]`（`conclusion === "是"`，禁写 `involved_fields` 与 `evidence_quotes`，`reason` 合法普通文本）<br>• 不通过分支：`["conclusion", "involved_fields", "evidence_quotes"?, "reason"]`（`conclusion === "否"`，`involved_fields` 为非空无重复标识符数组，**跨输入校验**：每个元素必须属于 `input.sentence` 声明的字段槽位集合；`evidence_quotes` 可选非空引文数组；`reason` 合法普通文本） | `bindings[*].ref`、`bindings[*].value`（字符串或字符串数组逐元素） |
| 7 | `"还原检查"`（`5.8`） | `["rendered_sentence", "materials", "fields"]`<br>• `rendered_sentence`：按 `5.7` 渲染出的句子（非空白无控制字符）<br>• `materials`：非空有效正文字符串数组<br>• `fields`：排除 `"待引导"`、`"受阻"` 与 `"暂缺"` 后的本实例字段数组（允许 `[]`），每项 `["identifier", "name", "description"?]`（`identifier` 合法且互不重复） | `["covered", "omitted", "unassigned"]`（三项均为数组，允许 `[]`）<br>• `covered[*]`：`["field", "quote"?]`<br>• `omitted[*]`：`["field", "quote", "reason"]`<br>• `unassigned[*]`：`["quote", "reason"]`<br>• **纯文本与跨输入校验**：`omitted[*].reason` 与 `unassigned[*].reason` 必须为合法普通文本（非空白、不含英文双引号 `"` 与控制字符）；`covered[*].field` 与 `omitted[*].field` 必须属于 `input.fields[*].identifier` | 无实例标识字段，深拷贝原样参与指纹 |

4. **第 7/8 层全部 `8` 种 AI 调用写入 `ai_call_log` 的 `execution_id` 与 `instance_position` 唯一映射**：
   - `execution_id` 恒填当前宿主实例所属 `inst.execution_id`；
   - `6` 种字段级调用——`"抽取"`（含单值值字段首次/重试/局部重抽，以及落地前尚无 `item_id` 的值列表第 `1..k` 项候选项抽取）、`"选择"`（含单值值/引用选择，以及落地前尚无 `item_id` 的值列表/引用列表第 `1..k` 项候选项选择）、`"定位出处"`、`"列项"`、`"列全核验"`、`"字段校验（自然语言）"`（含单值与列表落地前校验，以及复合子实例完结落地后或 `5.5`/`5.6`/`5.8` 解锁复核时的 `本身`/`每项`/`整体` 校验）——`instance_position` **统一固定填字段实例位置 `f"{inst.position}/{field}"`**；
   - `2` 种实例级调用——`"类型校验（自然语言）"` 与 `"还原检查"`——`instance_position` **统一固定填实例位置 `inst.position`**；
   - 若派生出的 `instance_position` 长度超过 `VARCHAR(512)` 列宽上限，在发起调用前整单回滚报 `STORAGE_CONFLICT`。

#### （五）运行时动态语义与问题记录闭环细则

1. **统一引文定位与 `ai_cache` / `ai_call_log` 精确落表顺序**：
   - 在第 7/8 层中，生成类与判断类 AI 输出的每一处原文引文 `quote`（含 `evidence_quotes[*]`、`missing_items[*].quote`、`explicit_more_quote`、`covered/omitted/unassigned[*].quote`）均按输出字段固定顺序在对应素材范围（列表逐项提取限定在该项定位出处 `[pos_i]` 内，其余在本实例 `materials` 位置列表内）调用 `4.6` `src.locate_quote` 机械定位：
     - 当 **`cache_hit == false`** 时：`src.locate_quote` 校验必须在写入 `ai_cache` 与 `ai_call_log` **之前**执行——任一引文返回 `QUOTE_NOT_FOUND` 或 `QUOTE_AMBIGUOUS`，立即按输出不合格判定为 **`AI_OUTPUT_INVALID`**，**`ai_cache` 写入 `0` 行**，`ai_call_log` 写入 `1` 行（`cache_hit = false`、`status = "FAILED"`、`reply = rawReplyText`、`error_message = "AI_OUTPUT_INVALID"`）；全部通过后才写入 `1` 行 `ai_cache` 与 `1` 行 `SUCCESS` 日志；
     - 当 **`cache_hit == true`** 时：命中 `ai_cache` 后不消费假 AI 脚本、`ai_cache` 保持不变，先在当前实例 `materials` 范围对缓存输出中的全部引文执行 `src.locate_quote`——全部唯一定位成功则写 `1` 行 `ai_call_log`（`cache_hit = true`、`status = "SUCCESS"`、`reply = cachedResponseJson`）；若任一引文在当前 `material_docs` / `materials` 下定位失败（如多份文档同文导致 `QUOTE_AMBIGUOUS` 或越出子片段导致 `QUOTE_NOT_FOUND`），写 `1` 行 `ai_call_log`（`cache_hit = true`、`status = "FAILED"`、`reply = cachedResponseJson`、`error_message = "AI_OUTPUT_INVALID"`）并返回 **`AI_OUTPUT_INVALID`**。
2. **`14` 类触发场景确定性无双引号问题模板、`previous_problem` 投影与 `p1 → p2` 因果链**：
   - **纯参数表达式类型校验（`used_fields == []`）交出规则**：对齐 `4.4` `prob.resolve`（`action == "交给用户"` 要求非空字段级 `involved_fields`），当 `used_fields == []` 的表达式类型校验需交出给用户时，`involved_fields` 统一固定取本实例按 `S4` 顺序排列的全部声明字段实例位置数组 `[f"{inst.position}/{fid}" for fid in type_plan.field_order]`；
   - **`problem.position` 字段级与实例级统一规则**：字段级问题——下述第 `1`–`9` 项、第 `10`–`11` 项中的**字段校验**（含单值复合与静态复合列表在子实例完结落地后的表达式/延后自然语言 `field_check`，以及 `5.5` 局部重抽、`5.6` 上层复核或 `5.8` `run.resume` 暂缓解锁复核中其他已确认字段或已落地列表字段 `other_field` 的 `每项`/`整体` `field_check` 不通过时的情形，此时字段非列项候选态故省略 `candidate_sources`，交出用户时 `involved_fields` 同样统一填 `[f"{inst.position}/{other_field}"]`）、第 `14` 项骨架字段失败——`problem.position` 统一填**字段实例位置 `f"{inst.position}/{field}"`**；实例级问题——第 `10`–`11` 项中的**类型校验**、第 `12` 项 `"遗漏"`、第 `13` 项 `"未归属"`——`problem.position` 统一填**实例位置 `inst.position`**（第 `13` 项填产生该未归属片段的原活跃实例位置 `origin_inst.position`）；
   - **条件键省略**：候选列表为 `0` 项时严格省略 `candidate_sources`（仅未落地列表字段且当轮候选项 `>= 1` 项时写出）；判断依据位置为 `0` 条时严格省略 `judgment.evidence`；
   - **`14` 类触发场景的 `found_at` 与 `judgment` 固定映射**（所有模板均不含英文双引号 `"`，不拼接原始表达式或带引号字面量原文）：
     1. 单值必填值字段未找到 / 单值必填引用目标列表为空：`kind = "缺失"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "抽取查找"}`，`conclusion = "未找到"`，`reason = "本实例素材中未找到字段<字段中文名>的内容"`（引用目标为空时 `"被引用目标列表为空，无法填写必填引用字段<字段中文名>"`）；
     2. 单值必填复合字段未定位到出处：`kind = "缺失"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "抽取查找"}`，`conclusion = "未找到"`，`reason = "本实例素材中未定位到复合字段<字段中文名>的出处"`；
     3. 单值值字段字面量类型检查不通过：`kind = "不清楚"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "类型检查"}`，`conclusion = "类型不符"`，`evidence = [<该值出处>]`，`reason = "提取内容不符合目标值类型的规范字面量写法"`；
     4. 列表列全核验 `has_duplicate: true`：`kind = "重复"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "列全核验"}`，`conclusion = "存在重复项"`，`evidence` 按 `duplicate_groups` 涉及序号升序去重取对应候选项出处，`reason = output.reason`；
     5. 列表列全核验 `has_duplicate: false, complete: false`：`kind = "未列全"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "列全核验"}`，`conclusion = "未列全"`，`evidence` 按序取 `missing_items[*].quote` 定位位置及可选 `explicit_more_quote` 定位位置，`reason = output.reason`；
     6. 列表项数 `k < min_items`：`kind = "缺失"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "列表项数检查"}`，`conclusion = "项数不足"`，`reason = "列项数量为<k>项，少于最少<min_items>项的要求"`；
     7. 列表项数 `k > max_items`：`kind = "不清楚"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "列表项数检查"}`，`conclusion = "项数超限"`，`reason = "列项数量为<k>项，多于最多<max_items>项的限制"`；
     8. 值/引用列表第 `i` 项（`1`-based）按出处无法提取/选择（含引用目标列表为 `0` 项）：`kind = "不清楚"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "抽取查找"}`，`evidence = [<第i项候选项出处>]`，`conclusion = "列表项无法提取"`、`reason = "第<i>项按其出处无法提取或选择有效值"`（引用目标为空时 `conclusion = "无法选择"`、`reason = "被引用目标列表为空，无法选择引用项"`）；
     9. 值列表第 `i` 项类型检查不通过：`kind = "不清楚"`，`position = f"{inst.position}/{field}"`，`found_at = {"kind": "核验", "name": "类型检查"}`，`conclusion = "类型不符"`，`evidence = [<第i项内定位出处>]`，`reason = "第<i>项提取内容不符合目标值类型的规范字面量写法"`；
     10. 表达式字段校验/类型校验不通过（字段校验 `position = f"{inst.position}/{field}"`，类型校验 `position = inst.position`）：`found_at = {"kind": "校验", "position": "<类型@版本>#..."}`，`judgment = {"kind": "系统计算", "expression": "<表达式原文>", "result": "<不成立|因空不成立|不清楚>"}`（字段校验记 `"不清楚"`；类型校验 `"不清楚"` 记 `"不清楚"`，其余记 `"矛盾"`）；
     11. 自然语言字段校验/类型校验 `conclusion == "否"`（字段校验 `position = f"{inst.position}/{field}"`、记 `"不清楚"`；类型校验 `position = inst.position`、记 `"矛盾"`）：`found_at = {"kind": "校验", "position": "<类型@版本>#..."}`，`judgment = {"kind": "判断", "conclusion": "否", "evidence"?: [...], "reason": output.reason}`；
     12. `"还原检查"` 非空 `omitted`（**单次还原检查多条 `omitted[*]` 合并为 `1` 条实例级 `"遗漏"` 问题**）：`kind = "遗漏"`，`position = inst.position`，`found_at = {"kind": "核验", "name": "还原检查"}`，`conclusion = "存在遗漏"`，`evidence` 按 `omitted` 原顺序收集各 `quote` 定位位置，`reason` 在单条时直取 `omitted[0].reason`、多条时按 `omitted` 原顺序拼接为 `"<字段1中文名>：<reason1>；<字段2中文名>：<reason2>"`（以全角 `"；"` 连接），**涉及字段 `involved_fields` 由 `omitted[*].field` 按本类型 `S4` 字段顺序去重保序**；
     13. 到达根实例未消去的未归属片段（逐条生成 `1` 条 `"未归属"` 问题）：`kind = "未归属"`，`position` 取产生该片段的原活跃实例位置 `origin_inst.position`，`found_at = {"kind": "核验", "name": "还原检查"}`，`conclusion = "未归属信息"`，**`evidence = [<该未归属片段的素材位置 "src/dN/a~b">]`**（严格使用合法素材位置，绝不填实例位置），`reason` 取产生实例终态 `"还原检查"` 输出（当次调用内存或 `ai_call_logs` 中匹配 `execution_id == origin_inst.execution_id`、`instance_position == origin_inst.position`、`call_kind == "还原检查"`、`status == "SUCCESS"` 的最后一条记录的 `reply` JSON）中对应 `unassigned[seq - 1].reason`（第 7 层单元测试仅静态预置 `state.unassigned` 而未预置对应 `ai_call_logs` 时，确定性回退为 `"素材片段汇总至根实例仍未归属任何字段"`）；
     14. `5.1` 骨架脚本 `"fail_problem"`：`position = f"{inst.position}/{field}"`，列表 `"重复"`/`"未列全"` 用 `found_at = "列全核验"`、其余用 `"抽取查找"`，`conclusion = "不通过"`，`reason = step.reason`。
   - **`ProblemSnapshot` 到重试 `previous_problem` 的确定性投影**：`kind = problem.kind`；`position = problem.position`；`candidate_sources` 仅在 `"列项"` 调用且原问题含 `candidate_sources` 时原样拷入；`found_at` 在 `"校验"` 分支取 `problem.found_at.position`、在 `"核验"` 分支取 `problem.found_at.name`；`reason` 在 `"判断"` 分支取 `problem.judgment.reason`、在 `"系统计算"` 分支固定格式化为 **`"表达式 " + problem.judgment.expression + " 计算结果为：" + problem.judgment.result`**。
   - **处理经过 `steps[*]` 与因果链（`p1` → `p2`）固定无双引号模板**：
     - 无重试直接交出：单值 `"缺失"` 写 `("交给用户", "本实例素材未找到内容，转交用户引导补充")`；相对时间无法比较 `"不清楚"` 写 `("交给用户", "相对时间先后无法确定，不自动重试，直接请用户确认")`；子实例已落入 `run_instance` 表（或 `0` 项复合列表确认落地）后的复合字段校验不通过 `"不清楚"` 写 `("交给用户", "子实例已落地后的复合字段校验未通过，不原地重试，转交用户引导")`；`5.5` 单元无法局部重抽的 `"矛盾"` 写 `("交给用户", "涉及字段已被使用或非单值字段，当前单元转交用户处理")`；纯参数 `used_fields == []` 矛盾在 `5.5`、`5.6`、`5.8` 均不触发作废重建，写 `("交给用户", "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导")`；根 `"未归属"` 写 `("交给设计", "汇总至根实例仍未归属，作为定义反馈交给设计")`；`5.1` 骨架 `"fail_problem"` 写 `("交给用户"|"交给设计", "骨架步骤脚本标记未解决并交出")`；
     - 可自动处理一次的问题（`action` 按动作固定取 `"重新抽取"` | `"重新选择"` | `"重新定位出处"` | `"重新列项"` | `"重新生成实例"`）：首轮不通过记 `p1`；若 `1` 次自动处理通过，`p1` 追加 `(<action>, "自动重试通过")` 并完结为 `outcome = "已解决（自动）"`；若 `1` 次自动处理仍不通过，生成 `p2`（`cause_problem_id = "p1"`），`p1` 追加 `(<action>, "自动重试未解决，引出问题 <p2>")`（保持 `hand_to = None, outcome = None`；若 `5.8` 重生成后新实例因含 `"待处理"` 字段暂缓第二次还原检查，则 `p1` 追加 `("重新生成实例", "已触发本实例重新生成，新实例存在待处理字段暂缓复核")`），`p2` 追加 `("交给用户", "自动处理1次后仍未解决，转交用户引导")`（若 `p2.kind == "重复"` 则追加 `("交给设计", "自动重新列项1次后仍存在重复，转交设计处理")`）并按去向完结为 `"交给用户"`（置 `"待引导"`）或 `"交给设计"`（`"重复"` 置 `"受阻"`）：
       - **单值字段自动重试 `1` 次后返回未找到（`found: false`）**：若该单值（值/复合/引用）字段声明为 `"可选"`，直接确认置空（跳过自身字段校验），`p1` 追加 `(<action>, "自动重试通过")` 并完结为 `outcome = "已解决（自动）"`；若该单值字段声明为 `"必填"`，按当轮未找到生成 `p2`（`kind = "缺失"`、`position = f"{inst.position}/{field}"`、`cause_problem_id = "p1"`、`found_at = {"kind": "核验", "name": "抽取查找"}`、`judgment` 同第 `1` 或 `2` 项），`p1` 追加 `(<action>, "自动重试未解决，引出问题 <p2>")`，`p2` 在 `5.2`–`5.4` / `5.8` 不再二次自动重试，直接追加 `("交给用户", "自动处理1次后仍未解决，转交用户引导")` 置字段为 `"待引导"`；
       - **列表重新列项 `1` 次后落入同类或另一类列表问题**：列表字段第 2 轮不论复现原问题还是落入 `"重复"` / `"未列全"` / `< min_items` `"缺失"` / `> max_items` 或逐项提取或类型检查或字段校验（含相对时间无法比较）`"不清楚"` 中的另一类列表问题，`p2` 均按第 2 轮实际新失败种类（带 `cause_problem_id = "p1"` 与第 2 轮非空候选项 `candidate_sources`）记录，`p1` 追加 `("重新列项", "自动重试未解决，引出问题 <p2>")`，`p2` 不再二次重新列项，直接按 `p2.kind` 交出（`"重复"` 交设计置 `"受阻"`，其余交用户置 `"待引导"`）。
3. **`5.4` 列表四步流程、落地前确定性求值顺序、零废标识落地（`G1`）与复合字段落地后校验边界**：
   - 复合列表、值类型列表、引用列表统一走：① `"列项"` → ② `"列全核验"`（`0` 项照常核验；同时有 `has_duplicate: true` 与 `complete: false` 时**优先记 `"重复"`**）与 `list_spec` 项数检查（`< min_items` 记 `"缺失"`，`> max_items` 记 `"不清楚"`）→ ③ **落地前逐项提取与本字段即时校验的确定性求值顺序**：值/引用列表以每项出处 `[pos_i]` 为唯一素材，**先按 `i = 1..k` 逐项完成 `"抽取"` / `"选择"` 与字面量类型检查（某项失败立即中止第 ③ 步触发重新列项），全部 `k` 项通过后再按该字段 `field_checks` 声明顺序 `1..m` 依次判定可立即判定的字段校验**（`0` 项跳过 `每项` 照判 `整体`，`k >= 1` 项的 `每项` 按 `1..k`、`整体` 判 `1` 次，首处不通过立即中止第 ③ 步触发重新列项，因外部绑定未就绪暂缓的跳过并记入 `deferred_checks`）；静态复合列表在落地前按 `field_checks` 声明顺序 `1..m` 依次判定不引用 `{本字段.子字段}` 且外部绑定已完结就绪的自然语言字段校验（`0` 项跳过 `每项` 照判 `整体`，`k >= 1` 项 `每项` 按 `1..k`、`整体` 判 `1` 次，首处不通过立即中止触发重新列项；表达式字段校验及引用 `{本字段.子字段}` 或外部未就绪绑定的自然语言字段校验在落地前跳过） → ④ 落地前任一步失败（相对时间无法比较除外）统一走单轮最多 `1` 次重新列项；重试仍失败则**列表不落地**（`items: []`、零 `run_instance` 标识消耗，落实 `G1`）；全部通过后一次性分配全局唯一标识落地（复合列表再逐项传参进入下层）。
   - **单值复合与静态复合列表在子实例完结落地后的 `field_checks` 判定与失败直交用户口径**（适用于 `unit.composite_field`、`unit.list_field` 及第 8 层 `run.execute`/`run.resume`）：进入并推进子实例后（对 `0` 项静态复合列表为确认落地 `items: []` 后），若该复合字段自身已满足 `is_field_value_ready(inst, field)`（单值子实例或复合列表全部 `1..k` 个子实例子树均满足 `is_composite_subtree_data_ready`）且该条校验引用的外部字段与 `$p` 参数均满足 `is_field_value_ready` / `is_param_value_ready`，按声明顺序 `1..m` 立即判定该复合字段上的表达式 `field_checks` 及此前因引用 `{本字段.子字段}`（或外部未就绪）暂缓的自然语言 `field_checks`（`0` 项跳过 `每项`，`每项` 按 `1..k`、`整体` 判 `1` 次；此时自然语言 `field_check` 的 `input.current` 均携带已完结子实例按 `5.7` 顶层渲染的完整句子 `"value"` 加 `"quote"`；若 `enter_child=false` / `enter_children=false` 或子实例/外部绑定尚未完结就绪，则列入 `deferred_checks`）。**当子实例已创建落入 `run_instance` 表（或 `0` 项静态复合列表确认落地）后该类 `field_check` 首处不通过时**：因已分配 `run_instance` 节点与列表槽位（守恒 `G1`/`G3`/`G4`），立即中止同字段后续校验，记录 `1` 条字段级 `"不清楚"` 问题（`position = f"{inst.position}/{field}"`，省略 `candidate_sources`），**不原地重定位出处或重新列项，亦不自动跨级作废父实例**，直接追加 `("交给用户", "子实例已落地后的复合字段校验未通过，不原地重试，转交用户引导")`（相对时间无法比较用其固定文案）并按 `"交给用户"`（`involved_fields = [f"{inst.position}/{field}"]`）将该复合字段（及已落地 `run_field_value` 行/`items[*]`）置为 `"待引导"`。
   - **引用目标列表已确认 `0` 项空列表时**：单值可选引用直接置 `"已确认"` 空（不调 `"选择"` AI），单值必填引用直接记 `"缺失"`；引用列表在 `"列项"` 列出 `0` 项并通过列全核验与 `min_items == 0` 时直接确认落地为空列表 `items: []`，若 `"列项"` 列出 `>= 1` 项并通过列全核验与项数检查，则在第 ③ 步不发起 `"选择"` AI 调用，直接记无可选目标的 `"不清楚"` 问题并触发最多 `1` 次重新列项。
4. **`5.5` 类型校验局部重抽与 `5.6` 重新生成、三步写库、上层原位换绑及 `previous_problem` 规则（`G2`、`G3`、`G4`）**：
   - **`5.5` 多无消费者单值字段局部重抽取边界**：当类型校验 `c_idx` 得出 `"矛盾"`（`p1`），且其涉及字段 `inv_fields` 非空、全部为单值值/引用字段且在 `type_plan.dependencies` 中尚无任何已开始处理的下游消费字段时，按 **`S4` 顺序**依次携带 `previous_problem` 对 `inv_fields` 各字段重抽取/重选择 `1` 次（后重抽字段的 `prior_fields` 使用前面刚重抽确认的新值）；**重抽取过程中若某字段自身遇缺失/类型检查/字段校验问题，生成 `p2`（`cause_problem_id = p1`）直接交出用户，严禁套娃二轮自动重试**；全部重抽通过后，先按 `S4` 复核本实例其他已确认字段上引用了 `inv_fields` 的 `field_checks`，再按 `1..c_idx` 顺序复核已通过的前置 `type_checks` 与当前 `c_idx` 校验（任一复核不通过同样记 `p2` 直接交用户，全部通过则 `p1` 记 `"已解决（自动）"`）；
   - **`used_fields == []` 纯参数表达式 `type_check` 矛盾分支**：因不涉及本实例任何抽取字段、作废重生成本实例不会改变传入参数，在 `5.5` `unit.type_check`、`5.6` `unit.regenerate(trigger="类型校验矛盾")` 与 `5.8` `run.execute` / `run.resume` 中**一律不触发作废重生成**——记实例级 `"矛盾"` 问题 `p1` 后直接追加 `("交给用户", "纯参数类型校验不成立，重生成本实例无法改变传入参数，直接转交用户引导")` 并按 `"交给用户"`（`involved_fields` 取本实例按 `S4` 顺序全部字段位置）将本实例全部字段置 `"待引导"`；在 `unit.regenerate(trigger="类型校验矛盾")` 中均返回 `regenerated: false`（仅 `trigger == "显式重建"` 无条件作废重建目标实例，并在新实例开头立即重判该纯参数校验后交用户）；
   - **三步无冲突写库顺序、作废元数据与不重建上层 `P` 的校验复核边界**：以实例 `C` 为起点重新生成时，新建起点实例标识记为 `C'`（`G3`），本次被新置为 `voided = 1` 的全部节点（`C` 及其旧下层后代，连同上层受依赖传播重跑字段下的旧复合子实例与旧 `LIST_ITEM_LEAF` 节点）其 `voided_by` 统一指向新建源头实例 `C'`，`void_reason` 固定取无双引号模板：`trigger == "类型校验矛盾"` 或问题 `pK` 触发未给自定义 `reason` 的起点子树写 `"因问题 <pK> 重新生成"`，给出 `input.reason` 的显式重建写 `input.reason`（未给 `reason` 与 `previous_problem_id` 时写 `"显式重新生成"`），上层因依赖传播连带作废的旧后序子节点写 `"因上游依赖重新生成而作废"`；同一写事务内严格按 **① 先将旧起点子树置 `voided = 1, active_marker = NULL, voided_by_instance_id = NULL`（释放 `uk_run_instance_active_list_item` 活跃槽位）→ ② 分配 `C'` 插入同 `item_seq` 新存活起点实例，不重建的活跃上层祖先链 `P`（从 `C` 父实例直至活跃根实例）保留原标识（若已 `COMPLETED` 则切回 `PROCESSING`，且在第 7 层 `unit.regenerate` 返回时新建子树 `C'` 与切回 `PROCESSING` 的活跃祖先链 `P` 统一保持 `PROCESSING`，不在该祖先链上的已完成兄弟子实例保持 `COMPLETED` 不变）原位将 `parent_field` 换绑至 `C'`，沿 `type_plan.dependencies` 先将受波及后序字段的旧子节点置 `voided = 1` 再按 `S4` 重跑字段与重判上层校验（落实 `G2`）→ ③ 将本次新置作废行的 `voided_by_instance_id` 统一回填指向 `C'`** 的三步顺序执行。在不重建上层 `P` 时（沿活跃祖先链逐层向上同理）：`P` 的 `parent_field` 自身不重跑进入子实例前的自然语言 `field_check`（但若 `parent_field` 带有子实例完结后才判定的表达式 `field_checks` 或引用 `{本字段.子字段}` 的延后自然语言 `field_checks` 且绑定已完结就绪，则照常复核）；记 `P` 上本次受影响字段集合为 `affected_fields`（初始为 `{parent_field}`，每沿 `dependencies` 重跑或因依赖未解锁重置回 `"待处理"` 一个后序字段即并入 `affected_fields`），先按 `S4` 顺序复核 `P` 上未重跑的 `"已确认"` 字段 `sib_f`（跳过空可选单值与 `0` 项列表的 `每项` 校验）中引用了 `affected_fields`（表达式 `used_fields` 或自然语言 `{...}` 首段字段名与 `affected_fields` 相交，或此前因 `C` 未完结暂缓现已满足完结就绪）且绑定全部就绪的 `field_checks`（不通过时记字段级 `"不清楚"` 问题，不扩大重建 `P`，直接追加 `("交给用户", "上层复核字段校验未通过，转交用户引导")`［相对时间无法比较用其固定文案］置 `sib_f` 为 `"待引导"`，若 `P` 上有依赖 `sib_f` 的已落地后序字段则作废其旧子节点并重置回 `"待处理"`），再按 `1..k` 顺序复核 `P` 上引用了 `affected_fields`（表达式 `used_fields` 与 `affected_fields` 相交；自然语言写了 `{...}` 时首段字段名与 `affected_fields` 相交，未写 `{...}` 时绑定本实例全部字段天然相交）且满足判定时机与完结就绪的 `type_checks`（固定输入未变直接命中 `ai_cache`；不通过时记实例级 `"不清楚"` 或 `"矛盾"` 问题，不自动扩大重建 `P`，直接追加 `("交给用户", "上层复核类型校验出现矛盾，不自动扩大重建范围，转交用户引导")`［相对时间无法比较用其固定文案］将涉及字段置 `"待引导"`、`P` 保持 `"处理中"`）；
   - **本实例因 `"矛盾"` 或 `"遗漏"` 重新生成时 `previous_problem` 的局部注入**：`previous_problem` 只传给该问题涉及字段（`矛盾` 的 `involved_fields`、`遗漏` 去重后的 `omitted[*].field`）的首次生成类 AI 调用，排在前面的无关字段不传 `previous_problem` 直接命中 `ai_cache` 复用；
   - **`unit.regenerate` 显式传入 `previous_problem_id` 的涉及字段反查与原问题更新/不变性规则**：
     1. `trigger == "类型校验矛盾"` 传入 `previous_problem_id = "p1"`：第 `2` 层拒绝同时传 `reason`（报 `FORMAT_VALUE_INVALID`）；第 `3` 层核对 `p1` 同执行存在（否则 `PROBLEM_NOT_FOUND`），且满足 `p1.position == target_inst.position`、`p1.kind == "矛盾"`、`p1.hand_to == None`、`p1.outcome == None`、`p1.found_at.kind == "校验"` 且 `p1.found_at.position` 匹配 `target_inst` 在 `type_plan.checks` 中声明的某条 `#类型校验N`（`form == "表达式"` 对应 `judgment.kind == "系统计算"` 且 `expression` 相等，`form == "自然语言"` 对应 `judgment.kind == "判断"`；任一不符报 `FORMAT_VALUE_INVALID`）。涉及字段 `inv_fields`（按 `S4` 去重保序）在表达式分支取 `type_plan.checks` 对应 `used_fields`，在自然语言分支从 `ai_call_logs` 逆序查找匹配 `execution_id == target_inst.execution_id`、`instance_position == target_inst.position`、`call_kind == "类型校验（自然语言）"`、`status == "SUCCESS"` 且 `prompt` JSON 中 `check_text` 等于该条校验原文、`reply` JSON 中 `conclusion == "否"` 的最后一条记录并取其 `involved_fields`（预置 `state` 缺失匹配日志时抛 `CaseStateError`）。对 `p1` 的更新：① `inv_fields == []` 纯参数矛盾交出 `p1` 返回 `regenerated: false`；② 全为无已处理下游消费者的单值值/引用字段时在原实例单次局部重抽复核更新 `p1` 并返回 `regenerated: false`；③ 其余触发 `C → C'` 整实例重建——`C'` 全部 `1..k` 类型校验通过则 `p1` 追加 `("重新生成实例", "自动重试通过")` 置 `outcome = "已解决（自动）"`，`C'` 存在因未完结字段/外部绑定而暂缓的类型校验（且已判校验无新失败）则 `p1` 追加 `("重新生成实例", "已触发本实例重新生成，新实例存在未完结字段暂缓类型校验复核")` 保持未结，`C'` 首条不通过类型校验得出 `"矛盾"` 或 `"不清楚"` 则在 `C'.position` 生 `p2`（`cause_problem_id = "p1"`）直交用户且 `p1` 追加 `("重新生成实例", "自动重试未解决，引出问题 <p2>")`（省略 `previous_problem_id` 现场跑出 `"矛盾"` `p1` 时同此规则；现场跑出相对时间 `"不清楚"` 直交用户返回 `regenerated: false`）；
     2. `trigger == "显式重建"` 传入可选 `previous_problem_id`：① 第 `3` 层核对 `p` 同执行存在（否则 `PROBLEM_NOT_FOUND`），`p.kind` 属于 `9` 类填写期阻塞类问题 `{"缺失", "来源不成立", "不清楚", "矛盾", "遗漏", "未列全", "定义失败", "重复", "不收敛"}`，且 `p.position` 等于实例级 `target_inst.position` 或该实例直接声明字段的字段级位置 `f"{target_inst.position}/{field}"`（对 `p.hand_to` 与 `p.outcome` 不设限制；不符报 `FORMAT_VALUE_INVALID`）；② `previous_problem` 注入范围：字段级位置仅传给 `C'` 该字段首次生成类 AI 调用，实例级 `"矛盾"` 反查 `inv_fields`（缺失自然语言日志抛 `CaseStateError`）仅传给 `inv_fields` 首次生成类 AI 调用，实例级 `"遗漏"` 从 `ai_call_logs` 逆序查找匹配 `target_inst.position` 的最后一条 `SUCCESS` 非空 `omitted` `"还原检查"` 回复（缺失抛 `CaseStateError`）取去重 `omitted[*].field` 仅传给这些字段首次生成类 AI 调用，其余实例级情形不注入；③ 显式重建对原问题记录 `p` 自身的 `steps`、`hand_to`、`outcome` **保持原样一字不改**。
5. **`5.7` 按值渲染与 `R6` 定义数据渲染细则**：
   - `def/core/text` 去外层英文双引号，其余 `5` 种内置值类型字面量按规范写法；
   - 下层复合句子与指向复合列表项的引用嵌入上层句子时，仅当末尾最后一个字符属于 `{"。", "！", "？", "；", ".", "!", "?", ";"}` 时去掉该末尾 `1` 个字符，保留 `）`、`”` 等配对右括号与右引号；顶层被渲染实例自身保留句末标点；
   - 已落地列表按 `1..k` 逐项渲染并用 `、` 连接（未完结的值/引用列表项显示 `"（待补：<列表字段名>）"`，未完结的复合子实例显示其内部带待补槽位的句子并去末尾 `1` 个句末点号）；
   - 片段 `[… | 为空时的写法]` 仅在可空槽位 `status == "已确认"` 且无值/`0` 项时显示 `为空时的写法`；处于 `"待引导"`、`"受阻"`、`"暂缺"`、`"待处理"` 且无已落地项时走左半边片段并将槽位显示为 `"（待补：<字段名称>）"`；
   - `R6` 定义数据与 `5` 个内置部件复合类型渲染：
     - `def/core/composite_type_def`（顶层或 `DEF_DATA` 嵌入）：统一渲染其 `name` 字段（已确认有值显示纯文本，未确认显示 `"（待补：名称）"`）；
     - `def/core/value_type_def`（顶层或 `DEF_DATA` 嵌入）：若 `base` 未确认直接显示 `"（待补：基础）"`；若 `base` 已确认，构造可选值部分（`options` 已确认 `0` 项为空；未确认且无已落地项为 `"（待补：可选值）"`［`options_ordered` 已确认为 `"是"` 时附 `"（有序）"`］；有已落地项逐项渲染顿号连接，未确认项写 `"（待补：可选值）"`，`options_ordered` 已确认为 `"是"` 附 `"（有序）"`、未确认附 `"（（待补：可选值有序））"`）与上下界部分（`min_value` / `max_value` 已确认无值为 `None`、已确认有值为字面量、未确认为 `"（待补：最小值）"` / `"（待补：最大值）"`，按双非空 `"X ~ Y"`、仅下界 `"不低于 X"`、仅上界 `"不高于 Y"` 格式化）：两部分均空时渲染 `base` 基础类型名（内置类型取类型库中文 `name`；`base` 为 `"dyn/…"` 或 `"{…}"` 时若本执行活跃实例树中存在对应定义数据实例则递归按 `value_type_def` 渲染，阶段 `7` 落地前或活跃树中未找到对应定义数据实例时确定性回退为原样输出 `base` 字符串本身；若 `base` 存有已定稿静态类型名且库中存在则取中文 `name`，否则回退原样输出），否则将非空部分按 `可选值 → 上下界` 以 `"，"` 连接；
     - 其余 `5` 个内置部件复合类型（`def/core/field`、`def/core/list_spec`、`def/core/param`、`def/core/argument`、`def/core/check`）：按各自在 `builtin.json` 中的 `sentence` 定义句模板渲染，其中 `def/core/type_ref` 字段（`field#type`、`param#type`）统一原样输出其存储的 `literal_value` 类型引用文本。
6. **`5.8` 还原检查时机、未归属双向消去与根终态守卫、第 8 层两阶段调度、实例完成四项充要条件与 `run.resume` 增量边界**：
   - 实例存在 `"待处理"` 字段时暂缓还原检查；无 `"待处理"` 字段时渲染本实例句子，排除 `"待引导"`、`"受阻"`、`"暂缺"` 字段后调用 `"还原检查"` AI；`omitted` 非空记 `"遗漏"` 问题并触发 `1` 次本实例重新生成（`previous_problem` 只传给遗漏字段；**首轮因非空 `omitted` 触发重生成时，首轮同时返回的 `unassigned` 绝不写入 `run_unassigned` 表**），重建后仍遗漏则交用户置 `"待引导"`；
   - **仅在不触发重生成的终态轮次**，对实例 `X` 先将当轮 `unassigned` 按连续递增 `seq` 以 `PENDING`（`"待汇总"`）写入 `run_unassigned`（当不重建的上层实例 `X` 因下层重生成或新字段推进而重新执行终态 `"还原检查"` 时，对同一 `instance_id` 已在 `run_unassigned` 中存在相同 `(doc_no, start_pos, end_pos)` 的片段去重不重复插行，避免重复上报同一未归属片段，并刷新 `X` 最新终态 `covered` 区间）；当 `bubble_unassigned == true`（默认 `true`，第 8 层恒为 `true`；`false` 时仅写 `X` 的 `PENDING` 记录）时：① 先向下消去 `X` 活跃下层子树中尚处 `PENDING` 的记录（用 `X` 自身除派发对应下层子树那条直接复合字段外的 `"已确认"` 字段 `run_value_source` $\cup$ 当轮终态 `covered` 区间）；② 再对 `X` 活跃子树（含 `X` 自身）仍处 `PENDING` 的记录沿活跃祖先链逐层向上，在上层实例 `P` 中收集**除派发该下层的那条直接复合字段之外**的所有 `"已确认"` 字段在同一文档 `src/dN` 上的区间（`run_value_source` $\cup$ 若 `P` 已完成终态还原检查则并入 `P` 终态还原检查归入该字段的 `covered` 区间；整份文档 `src/dN` 视为 `[1, char_count]`），按整数码点闭区间合并规则（排序后 `next_start <= cur_end + 1` 合并相连）判断并集是否完整覆盖 `[a, b]`，覆盖则置 `ELIMINATED` 并记 `P` 与按 `S4` 优先独立覆盖（否则首个相交）的字段标识符；③ **下层重生成对上层还原检查的失效传播与根实例终态守卫上报（规范 `五、15` 第 3 条、`DEC-20261226-01` 第 4 条）**：当子实例作废重生成（`C → C'`）时，同步清除其全部不重建的活跃上层祖先 `P` 的当次终态还原检查标记与 `covered` 缓存，使 `P` 在下层完结后重新判定 `"还原检查"`（固定输入未变时自动命中 `ai_cache`）；活跃实例 `A` 满足“已完成终态还原检查”当且仅当 `A` 无 `"待处理"` 字段且满足：`A.status == "已完成"`，或 `A` 在当次会话已完成最新终态轮还原检查（且其后未被下层重生成失效），或 `ai_call_logs` 中存在匹配 `execution_id == A.execution_id`、`instance_position == A.position`、`call_kind == "还原检查"`、`status == "SUCCESS"` 的最近一条日志（下标 `last_idx`）且同时满足“`A` 不在当前重生成失效集合中、`ai_call_logs[last_idx + 1:]` 中不存在 `A` 自身字段或 `A` 活跃严格下层子树实例的生成类（`"抽取"`/`"选择"`/`"定位出处"`/`"列项"`）或 `"还原检查"` `SUCCESS` 日志、且 `A` 的活跃严格下层 `COMPOSITE` 子孙均已完成终态还原检查”；仅当从产生实例到活跃根实例的活跃祖先链直至活跃根实例自身全部已完成终态还原检查时，仍处 `PENDING` 的记录才按 `run_unassigned.id ASC` 逐条生成 `"未归属"` 问题交设计并置 `REPORTED`（否则保持 `PENDING`）；
   - **第 8 层同轮两阶段调度时序守卫与 `5.8` 实例置 `"已完成"` 的四项充要条件**：① 第 8 层（`run.execute`、`run.resume`）同轮先在第一阶段循环推进整棵活跃树所有依赖已解锁的 `"待处理"` 字段并实时扫描解锁执行新满足完结就绪的暂缓 `field_checks` 与 `type_checks` 直至不动点，再在第二阶段自底向上对无 `"待处理"` 字段且尚未完成终态还原检查的活跃实例执行 `"还原检查"` 与完结流转；② 在 `5.8`（含 `unit.reconstruct`、`run.execute`、`run.resume`）中，活跃复合实例 `X` 置为 `status = "已完成"` **当且仅当同时满足四项充要条件**：`X` 自身全部声明字段均为 `"已确认"`、**`X` 本实例无任何尚未判定的暂缓 `field_check` 与暂缓 `type_check`**（含因外部字段、外部复合子树或按引用列表参数 `$p` 中兄弟复合项未完结而暂缓的校验）、`X` 已完成终态轮 `"还原检查"` 且无未解决 `"遗漏"`、`X` 的全部活跃直接下层 `COMPOSITE` 子实例均为 `"已完成"`（任一不满足则 `X` 及其活跃祖先链保持 `"处理中"`）；
   - **`run.resume` 增量解锁边界**：对调用前已处于 `"已确认"` 的字段绝不重跑其提取及调用前已执行过的 `field_checks`（对自然语言 `type_check` 与表达式 `type_check` 对称地按其实际引用的 `{名字}` 字段与 `$p` 参数在暂停前是否均已完结就绪——未写 `{名字}` 时核对本实例全部字段——且实例无 `"待处理"` 字段判定暂停前是否已通过，确保用户补充无关字段时绝不重跑已通过的自然语言类型校验）；仅对新推进字段执行校验，并在新字段确认或下层复合子树新完结时解锁执行此前暂缓的 `field_checks`（该实例尚未跑过终态还原检查且字段为无下游已处理消费者的单值值/引用字段时局部重试 `1` 次，否则记 `"不清楚"` 直交用户置 `"待引导"`）、此前暂缓的 `type_checks`（若该实例调用前已跑过终态还原检查而保持 `"处理中"`：通过且无重生成时满足四项充要条件直接流转为 `"已完成"` 不重跑还原检查，非纯参数 `"矛盾"` 则触发 `1` 次 `X → X'` 本实例重生成并同步令不重建的活跃上层祖先在第二阶段重新判定 `"还原检查"`），以及调用前尚未完成终态还原检查（或因自身/下层重生成、新推进而已失效）且本次无 `"待处理"` 字段的活跃实例 `"还原检查"`。
7. **未完结复合子树完结谓词、三类 `dependencies` 解锁条件与按需 `EvalEnvironment` `bindings` 暂缓规则**：
   - **完结谓词**：活跃复合实例 `inst` 满足 `is_composite_subtree_data_ready(inst)` 当且仅当 `inst` 自身全部声明字段均为 `"已确认"`，且其全部非空下层复合子实例及引用链最终指向的复合列表项实例均活跃并递归满足 `is_composite_subtree_data_ready`；字段 `f` 满足 `is_field_value_ready(inst, f)` 当且仅当 `inst.fields[f].status == "已确认"` 且直接关联或引用指向的复合实例（若有）均满足 `is_composite_subtree_data_ready`；参数 `$p` 满足 `is_param_value_ready(inst, p)` 当且仅当按值传递（进入实例时已完结），或按引用列表参数 `ref_list` 所引每一项活跃复合列表项实例均满足 `is_composite_subtree_data_ready`；
   - **三类 `dependencies` 解锁条件**：① `"动态类型"`：路径各段至定义字段均为 `"已确认"`；② `"引用"` 与**按引用传列表**（`kind == "引用"`，或 `kind == "传参"` 且目标参数 `passing_mode == "按引用"`）：沿 `from_path` 各段至终点列表字段均为 `"已确认"`（途中经过已确认无值的空可选复合/引用即确定为空列表 `[]` 视为解锁；不要求终点复合列表元素内部子树完结）；③ **按值传参**（`kind == "传参"` 且目标参数 `passing_mode == "按值"`）：沿 `from_path` 中间段均为 `"已确认"`，且若未在途中因空可选单值短路为空，终点字段满足 `is_field_value_ready`；任一入边未解锁时第 8 层跳过保持 `"待处理"`，第 7 层直调返回 `DEPENDENCY_NOT_READY`；
   - **按需 `EvalEnvironment` `bindings` 与暂缓规则**：送入 `4.3` 求值环境的 `bindings` 仅按需构造该表达式句法树实际引用的本类型声明字段、本字段（`field_check`）及实际引用的 `$p` 参数（不塞入未引用的无关 `$参数` 或无关字段）；凡表达式所涉外部字段不满足 `is_field_value_ready`、非空复合字段自身尚未满足 `is_field_value_ready`、当前引用选中目标复合实例未满足 `is_composite_subtree_data_ready`、或实际引用的按引用列表参数 `$p` 不满足 `is_param_value_ready`，一律记为暂缓（写入 `deferred_checks` 或 `check_results` `"暂缓"`），绝不穿透抛出 `EVAL_BINDING_INVALID`；自然语言 `field_check` 引用未完结 `{名字}`（含未完结 `{$p}` / `{$p.sub}` 或进入子实例前的 `{本字段.子字段}`）时记入 `deferred_checks` 暂缓；自然语言 `type_check` 在含 `"待处理"` 字段、所写 `{名字}`（含 `{$p}`）未完结、或未写任何 `{名字}` 而本实例存在任一声明字段不满足 `is_field_value_ready` 时一律暂缓。

#### （六）全部 `13` 个新增能力、第 `0`–`3` 层检查顺序与 `207` 项 `(capability, error_code)` 映射

1. **第 `0`–`3` 层检查顺序**（每层全量通过后进入下一层，同层多错按表格左起参数顺序在首处错误返回）：
   - **第 `0` 层**：顶层 `input` 非 JSON 对象 → 挂空前后状态快照返回 `FORMAT_STRUCTURE_INVALID`；顶层为对象且含 `"state"` 时按所属运行态分级（第 A/B/C 级）校验装入（不合规抛 `CaseStateError`），去掉 `"state"` 后记为 `body`。
   - **第 `1` 层**：顶层 `input` 为空对象 `{}`，或 `body` 直接属性值为 `null`、`{}`、未放行的 `[]` → `FORMAT_STRUCTURE_INVALID`；`body` 含未知键 → `FORMAT_KEY_UNKNOWN`；缺必填键（或 `raw_docs` 与 `materials` 二选一均未给）→ `FORMAT_KEY_MISSING`；`raw_docs` 与 `materials` 同时给出 → `FORMAT_STRUCTURE_INVALID`。
   - **第 `2` 层**：按固定参数顺序校验词法与子结构（`execution_id` → `EXECUTION_ID_INVALID`；`instance_id` / `target_instance_id` → `INSTANCE_ID_INVALID`；`field` → `IDENTIFIER_INVALID`；`previous_problem_id` → `PROBLEM_ID_INVALID`；`materials` 非数组报 `FORMAT_VALUE_INVALID`、元素非法报 `MATERIAL_POSITION_INVALID`；`raw_docs` 非数组或元素对象键错误按 `FORMAT_VALUE_INVALID` / `FORMAT_KEY_UNKNOWN` / `FORMAT_KEY_MISSING`、正文空白或含 `\u0000` 报 `MATERIAL_CONTENT_EMPTY`；其他标量枚举/布尔/正整数如 `trigger`/`reason`/`check_index`/`enter_child`/`enter_children`/`bubble_unassigned`/`model_instance`/`prompt_version` → `FORMAT_VALUE_INVALID`；`params` / `root_params` 纯 JSON 形态与词法 → `PARAM_BINDING_INVALID`；`step_script` → `STEP_SCRIPT_INVALID`；`fake_ai` → `FAKE_AI_SCRIPT_INVALID`）。
   - **第 `3` 层**：数据库状态存在性与业务前置守卫（第 8 层：`EXECUTION_NOT_FOUND` → `PLAN_NOT_FOUND` → `EXECUTION_STATE_INVALID` → `ENTRY_PARAMS_UNBOUND` / `ROOT_INSTANCE_NOT_FOUND` → 素材存在与越界 `MATERIAL_DOC_NOT_FOUND` / `MATERIAL_RANGE_OUT_OF_BOUNDS` → 模型启用核对 `MODEL_INSTANCE_NOT_FOUND` / `MODEL_INSTANCE_DISABLED`；第 7 层：`INSTANCE_NOT_FOUND`［含传入 `LIST_ITEM_LEAF` 节点］→ `INSTANCE_ALREADY_VOIDED` / `INSTANCE_IMMUTABLE` → 非 `unit.render` 传入 `R6` 内置 `def/core/*` 实例报 `FORMAT_VALUE_INVALID` → 对照目标类型 `TypeDef.params` 与 `type_plan.params` 校验 `params` / `root_params` 语义与同执行目标实例报 `PARAM_BINDING_INVALID` → `FIELD_NOT_DECLARED` / `CHECK_NOT_DECLARED` / `PROBLEM_NOT_FOUND`［及 `unit.regenerate` 问题配对不符报 `FORMAT_VALUE_INVALID`］→ `FIELD_KIND_MISMATCH` → `FIELD_NOT_PENDING` → `DEPENDENCY_NOT_READY` → `INSTANCE_MATERIAL_EMPTY` → `MODEL_INSTANCE_NOT_FOUND` / `MODEL_INSTANCE_DISABLED`）→ 运行期脚本/AI/存储错误（`STEP_SCRIPT_NO_MATCH` / `FAKE_AI_NO_MATCH` / `AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID` / `STORAGE_CONFLICT`）。
2. **阶段 5 新增 `13` 个能力总表**：

| 能力名 | 步骤 / 用例组 | 输入（除可选 `"state"` 外） | `ok` 输出固定键序（`?` 为条件键，无值省略） | 允许错误码集合（共 `207` 项） |
|---|---|---|---|---|
| `run.start_skeleton` | `5.1` / `TC-RUN-EXEC` | `{"execution_id": "r01", "raw_docs"?: […], "materials"?: […], "step_script": <脚本>}` | `["execution", "root_instance_id", "advanced_fields", "instances", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`MATERIAL_CONTENT_EMPTY`、`STEP_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ENTRY_PARAMS_UNBOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`STEP_SCRIPT_NO_MATCH`、`STORAGE_CONFLICT`（`16`） |
| `run.resume_skeleton` | `5.1` / `TC-RUN-EXEC` | `{"execution_id": "r01", "step_script": <脚本>}` | `["execution", "root_instance_id", "advanced_fields", "instances", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`STEP_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`STEP_SCRIPT_NO_MATCH`、`STORAGE_CONFLICT`（`11`） |
| `run.get_state` | `5.1` / `TC-RUN-EXEC` | `{"execution_id": "r01"}` | `["execution", "root_instance_id"?, "instances", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`EXECUTION_NOT_FOUND`（`5`） |
| `unit.value_field` | `5.2` / `TC-RUN-VAL` | `{"instance_id": "r01", "field": 字段名, "params"?: {…}, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "deferred_checks", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`IDENTIFIER_INVALID`、`PARAM_BINDING_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`FIELD_NOT_DECLARED`、`FIELD_KIND_MISMATCH`、`FIELD_NOT_PENDING`、`INSTANCE_MATERIAL_EMPTY`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`20`） |
| `unit.composite_field` | `5.3` / `TC-RUN-COMP` | `{"instance_id": "r01", "field": 字段名, "params"?: {…}, "enter_child"?: bool, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "child_instance"?, "child_args"?, "deferred_checks", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`IDENTIFIER_INVALID`、`PARAM_BINDING_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`FIELD_NOT_DECLARED`、`FIELD_KIND_MISMATCH`、`FIELD_NOT_PENDING`、`DEPENDENCY_NOT_READY`、`INSTANCE_MATERIAL_EMPTY`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`21`） |
| `unit.list_field` | `5.4` / `TC-RUN-LIST` | `{"instance_id": "r01", "field": 字段名, "params"?: {…}, "enter_children"?: bool, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "child_instances"?, "deferred_checks", "problems"]` | 同 `unit.composite_field`（`21`） |
| `unit.ref_field` | `5.4` / `TC-RUN-LIST` | `{"instance_id": "r01", "field": 字段名, "params"?: {…}, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "deferred_checks", "problems"]` | 同 `unit.composite_field`（`21`） |
| `unit.type_check` | `5.5` / `TC-RUN-CHK` | `{"instance_id": "r01", "params"?: {…}, "check_index"?: 正整数, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "check_results", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`PARAM_BINDING_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`CHECK_NOT_DECLARED`、`INSTANCE_MATERIAL_EMPTY`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`17`） |
| `unit.regenerate` | `5.6` / `TC-RUN-REGEN` | `{"target_instance_id": "r02", "trigger": "显式重建"\|"类型校验矛盾", "reason"?: …, "previous_problem_id"?: "p1", "root_params"?: {…}, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["regenerated", "new_target_instance_id"?, "voided_ids", "regenerated_fields", "cache_hit_count", "instances", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`PROBLEM_ID_INVALID`、`PARAM_BINDING_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_ALREADY_VOIDED`、`PROBLEM_NOT_FOUND`、`INSTANCE_MATERIAL_EMPTY`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`18`） |
| `unit.render` | `5.7` / `TC-RENDER` | `{"instance_id": "r01"}` | `["instance_id", "position", "type", "rendered"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`INSTANCE_ID_INVALID`、`INSTANCE_NOT_FOUND`（`5`） |
| `unit.reconstruct` | `5.8` / `TC-RUN-RECON` | `{"instance_id": "r01", "bubble_unassigned"?: bool, "root_params"?: {…}, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "status", "rendered_sentence"?, "covered"?, "omitted"?, "unassigned", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`INSTANCE_ID_INVALID`、`PARAM_BINDING_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`INSTANCE_MATERIAL_EMPTY`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`16`） |
| `run.execute` | `5.8` / `TC-RUN-RECON` | `{"execution_id": "r01", "raw_docs"?: […], "materials"?: […], "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["execution", "root_instance_id", "rendered_root", "instances", "problems", "unassigned"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`MATERIAL_POSITION_INVALID`、`MATERIAL_CONTENT_EMPTY`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ENTRY_PARAMS_UNBOUND`、`MATERIAL_DOC_NOT_FOUND`、`MATERIAL_RANGE_OUT_OF_BOUNDS`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`20`） |
| `run.resume` | `5.8` / `TC-RUN-RECON` | `{"execution_id": "r01", "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["execution", "root_instance_id", "rendered_root", "instances", "problems", "unassigned"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`FORMAT_VALUE_INVALID`、`EXECUTION_ID_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`16`） |

3. **嵌套输入/输出结构、默认值与第 7 层计划获取细则**：
   - **`baton-step-script/1` 脚本格式与 `ok.advanced_fields[*]`（`5.1`）**：顶层固定键集合 `{"format": "baton-step-script/1", "steps": [...]}`（`steps` 允许 `[]`）；每条步骤允许键为 `{"match", "times"?, "action", ...动作专属键}`，其中 `match` 为必填非空对象 `{"field": 标识符, "type"?: "def/…@N", "instance_position"?: 实例位置}`，`times` 为可选正整数 `1..1000`（默认 `1`），`action` 五选一：① `"confirm_literal"`（必填 `"value"`，可选非空 `"materials"` 默认取本实例首条素材；运行期校验字面量符合该内置值类型规范写法）；② `"confirm_empty"`（无载荷，仅适用于可选单值或 `min_items == 0` 的 `0` 项空列表）；③ `"confirm_ref"`（单值引用必填正整数 `"target_index"`，引用列表必填非空正整数数组 `"target_indices"`［`0` 项空引用列表统一用 `"confirm_empty"`］，可选非空 `"materials"`）；④ `"confirm_composite"`（单值复合可选非空 `"materials"` 默认继承本实例素材；复合列表必填非空二维素材位置数组 `"item_materials"`［内层每项亦为非空素材位置数组，`0` 项空复合列表统一用 `"confirm_empty"`］且外层长度满足 `min_items..max_items`；创建子实例后立即深度优先进入子实例按 `S4` 推进）；⑤ `"fail_problem"`（必填 `"problem_kind"` 取 `{"缺失", "不清楚", "矛盾", "遗漏", "未列全", "重复"}` 与合法普通文本 `"reason"`，记录问题并交出置 `"待引导"` 或 `"受阻"`）。结构/键/词法/载荷与目标字段形态不兼容或脚本素材位置不存在/越界一律整单回滚报 `STEP_SCRIPT_INVALID`；推进到依赖已解锁的 `"待处理"` 字段但无 `remaining > 0` 的匹配步骤时整单回滚（`after == before`）报 `STEP_SCRIPT_NO_MATCH`；`ok["advanced_fields"][*]` 按本次实际消费脚本推进的时间顺序记录已执行字段，固定键序 `["instance_id", "field", "position", "action", "after_status"]`。
   - **`params` / `root_params` 结构与第 `2` / `3` 层校验分工**：顶层为非空对象 `{ "<param_ident>": <ParamBindingNode>, ... }`（省略时默认 `{}`）：按引用列表参数（`passing_mode == "按引用"`）为 `{"kind": "ref_list", "item_ids": ["r02", ...]}`（`item_ids` 允许 `[]`，非空时元素互不重复且在第 `3` 层核对为同执行真实存在的活跃未作废列表项 `run_instance.ident` 且元素类型匹配参数 `type`，允许该活跃复合列表项尚处 `"处理中"` 未完结）；按值参数（`passing_mode == "按值"`）支持单值字面量 `{"kind": "value", "value": "..."}`、单值复合 `{"kind": "value", "instance_id": "r02"}`（第 `3` 层核对为同执行活跃且满足 `is_composite_subtree_data_ready` 的完结复合实例）或内联 `{"kind": "value", "fields": {...}}`（递归提供完结字段值）、空可选单值 `{"kind": "value", "empty": true}`、按值列表 `{"kind": "value", "items": [...]}`（`items` 允许 `[]`，复合元素引用 `{"instance_id": "r02"}` 或内联 `{"fields": {...}}` 同样要求递归完结）。第 `2` 层仅查纯 JSON 形态与标识符/实例 ID 词法（不符报 `PARAM_BINDING_INVALID`）；第 `3` 层对照目标类型 `TypeDef.params` 与 `type_plan.params` 核对语义与完结性（不符报 `PARAM_BINDING_INVALID`）。
   - **`raw_docs`、顶层 `root_instance_id`、集合过滤排序及嵌套输出结构**：`raw_docs`（与 `materials` 二选一互斥）为非空数组，元素支持正文字符串（默认 `source = "原始数据"`）或 `{"content": "...", "source"?: "原始数据"|"用户补充"}`（非两值枚举于第 `2` 层报 `FORMAT_VALUE_INVALID`），按该执行当前最大 `doc_no` 之后连续追加登记并作为根实例初始 `"上层传下"` 素材；顶层 `ok["root_instance_id"]` 输出本执行当前存活根实例 `ident`（`ok["execution"]["root_instance_id"]` 仍恒等于 `execution_id`，`run.get_state` 无存活根实例时省略顶层 `root_instance_id`）；第 8 层 `run.*` 与 `unit.regenerate` 的 `ok["instances"]`、`ok["problems"]` 及 `unit.reconstruct`、`run.execute`、`run.resume` 的 `ok["unassigned"]` 均按目标 `execution_id` 过滤升序输出，单实例第 7 层单元的 `ok["problems"]` 按 `problem_no ASC` 输出本次调用在该执行新增的问题切片；`deferred_checks[*]` 固定键序 `["at", "scope", "form", "reason"]`（`reason` 固定为 `"依赖字段尚未确认完结"`）；`unit.composite_field` 默认 `enter_child = true`，创建子实例时同时输出 `child_instance` 与 `child_args`（每项 `["param", "passing_mode", "value"]`），`deferred_checks` 恒出现；`unit.list_field` 默认 `enter_children = true`，仅静态复合列表已确认落地时输出 `child_instances`；`unit.type_check` 的 `check_results[*]` 固定键序 `["check_index", "at", "form", "status", "eval_result"?, "problem_id"?, "retried_fields"?, "retry_resolved"?]`（`status` 取 `{"暂缓", "通过", "重试后通过", "未通过（待引导）"}`）；`unit.regenerate` 的 `regenerated_fields[*]` 固定键序 `["instance_id", "field", "position", "reason", "after_status"]`（`reason` 取 `"起点换绑"` | `"依赖传播"`），`cache_hit_count` 为本次调用新增 `ai_call_logs` 中 `cache_hit == true and status == "SUCCESS"` 的条数；`unit.reconstruct` 默认 `bubble_unassigned = true`，`status` 取 `{"暂缓", "通过", "重试后通过", "未通过（待引导）"}`（`"暂缓"` 时省略 `rendered_sentence`、`covered`、`omitted`），`covered[*]` 为 `["field", "quote"?, "position"?]`，`omitted[*]` 为 `["field", "quote", "position", "reason"]`。
   - **第 7 层计划获取与状态防护**：第 7 层 `unit.*`（除 `unit.render` 外）优先读取所属执行在 `run_plan` 中已存的 `baton-plan/1` 快照，未携带 `plan` 时从当前 `state.finalized` 即时推导（违反 `L1`/`L2` 抛 `CaseStateError`）；第 8 层 `run.start_skeleton`、`run.resume_skeleton`、`run.execute`、`run.resume` 强制要求 `run_plan` 存在（缺失报 `PLAN_NOT_FOUND`）；`run.start_skeleton` 与 `run.execute` 仅接受 `status == "已就绪"` 的执行（其余报 `EXECUTION_STATE_INVALID`）。

### 10. 异常修补与人工交互（计划 6.1–6.4）

#### （一）跨步正交能力划分与既有单元兼容约定

阶段 6（计划 `6.1`–`6.4`）覆盖《元逻辑》第五章第 5 节（缺失的异常修补：回查与推断）、第 13 节（引导与回答、影响范围判定与向上传递）、第 14 节（暂缺与依赖级联）及第 16 节（执行结束判定与暂缺人工确认完结）。为确保后续步骤 `6.1 → 6.2 → 6.3 → 6.4` 逐步将对应用例组注册进验证台与 `LangCaseTest` 时正交激活、零回归冲突，阶段 6 按步骤一对一划分为 4 个独立用例组（`spec_version: "9.20"`）：

| 用例组 | 对应计划步骤 | 涉及能力 | 核心验收边界 |
|---|---|---|---|
| `TC-RUN-LOOKUP` | `6.1` 缺失的异常修补：回查与推断 | `ai.call`、`ai.call_sequence`、`unit.lookup`、`run.execute`、`run.resume` | 3 类新增 AI 调用（`"回查核验（归属）"`、`"推断"`、`"推断核验"`）、自近向远逐层祖先回查、三项回查核验（唯一、未被占用、归属）、素材并入与上报 `"派发不足"`、单次推断与推断核验、`basis_positions` 逆向映射、耗尽转 `"待引导"` |
| `TC-RUN-GUIDE` | `6.2` 引导与回答、整单暂缺及依赖级联 | `ai.call`、`ai.call_sequence`、`unit.guide_question`、`run.answer_local`、`run.mark_missing_temp` | `V14` 人工注解表（`run_annotation`、`run_annotation_evidence`）、`"生成引导问题"` AI 契约、按实例 `S4` 字段交织深入子实例的前序问题选择与 `cause_problem_id` 谱系轮询续问、`0` 候选引用字段降级开放题、默认本实例重建回答闭环、给不出整单记为 `"暂缺"` 与多跳依赖机械级联 |
| `TC-RUN-IMPACT` | `6.3` 影响范围判定与复合多段出处精准派发 | `ai.call`、`ai.call_sequence`、`unit.composite_field`、`unit.list_field`、`unit.impact_scope`、`run.answer_with_impact` | `"影响范围判定"` AI 契约与跨执行 `ai_cache` 终点重绑定、复合 `"定位出处"` / `"列项"` / `"列全核验"` / `"字段校验（自然语言）"` 多段 `quotes` 向后兼容扩展、祖先链上浮判定与多段跨文档精准派发（防兄弟全子树广播串味）、被作废子树未结用户问题按结构槽位确定性结算 |
| `TC-RUN-END` | `6.4` 执行结束判定与暂缺人工确认完结 | `run.execute`、`run.resume`、`run.answer_local`、`run.mark_missing_temp`、`run.answer_with_impact`、`run.confirm_missing_temp` | 三分支自动结束判定（全确认自动 `完成`；无 `待处理`/`待引导` 且含 `受阻` 自动 `未完成`；含 `待引导` 或无 `受阻` 含 `暂缺` 保持 `执行中`）、显式确认依据防过期盲签（`MISSING_CONFIRMATION_STALE`）、`"确认完成"` 全树封板 `G4` 不可变与 `"放弃"` 结束为 `未完成` |

**与阶段 4–5 既有能力的兼容约定**：
- 既有第 6 层 `ai.call` / `ai.call_sequence` 用例组 `TC-AI` 保持原样不变；阶段 6 新增的 5 类 AI 契约及多段 `quotes` 契约用例归入对应步骤的 `TC-RUN-*` 用例组；
- 既有第 7 层单步原子单元 `unit.value_field`（`5.2`）与 `unit.ref_field`（`5.4`）保持“仅在本实例素材提取/选择，缺失不跨层回查亦不推断”的原契约不变；完整规范 `五、5` 查找链在第 7 层独立为 `unit.lookup`（`6.1`），并在第 8 层 `ExecutionEngine` 推进单值必填内置值/引用字段时统一接入；
- 步骤 `6.2` 默认本实例重生成的用户回答能力命名为 `run.answer_local`（`impact_status = "DEFAULT_LOCAL"`），步骤 `6.3` 接入 `"影响范围判定"` 的完整用户回答能力独立命名为 `run.answer_with_impact`（`impact_status` 为 `"NO_PROPAGATE"` 或 `"PROPAGATED"`），两者输入输出签名同构、跨步互不覆盖。

#### （二）步骤 `6.2` 新增人工注解运行表 `run_annotation` 与 `run_annotation_evidence` 精确 DDL（`V14`）

遵循 `docs/design/db-schema.md` 原则 `R1`–`R7`（位置与关联对象全走外键、零 JSON 大字段存结构化事实、`1` 基双闭 Unicode 码点区间与 `V10`/`V11`/`V13` 完全同构、只增不删、不设外键级联删除/更新动作、同执行复合外键防跨执行串指）。由于既有 `V9`、`V10`、`V11` 中被引用父表尚未建立 `(id, execution_id)` 唯一键，为保证 MySQL 8 InnoDB 与 H2 `MODE=MySQL` 双端均可直接建立同执行复合外键，迁移文件 `V14` 先补齐 3 条父表复合唯一约束再建两张人工注解表：

1. **步骤 `6.2` 建表与补加唯一键：`run_annotation`、`run_annotation_evidence`**

```sql
ALTER TABLE run_material_doc
    ADD CONSTRAINT uk_run_material_doc_id_exec UNIQUE (id, execution_id);

ALTER TABLE run_instance
    ADD CONSTRAINT uk_run_instance_id_exec UNIQUE (id, execution_id);

ALTER TABLE run_problem
    ADD CONSTRAINT uk_run_problem_id_exec UNIQUE (id, execution_id);

CREATE TABLE run_annotation (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    annotation_no INT NOT NULL COMMENT '本执行内单调递增注解序号，从1开始(对应标识 a1, a2...)',
    asking_instance_id BIGINT NOT NULL COMMENT '提问当时的复合实例(run_instance.id，即使后续重建作废仍保留追溯链)',
    asking_field_ident VARCHAR(128) NOT NULL COMMENT '当次提问的字段标识符',
    problem_id BIGINT NOT NULL COMMENT '所针对的待引导问题(run_problem.id)',
    material_doc_id BIGINT NOT NULL COMMENT '登记的用户补充素材文档(run_material_doc.id)',
    question_text TEXT NOT NULL COMMENT '当次向用户提的问题原文',
    impact_status VARCHAR(24) NOT NULL COMMENT '影响范围判定状态: DEFAULT_LOCAL 6.2默认本实例 | NO_PROPAGATE 6.3判定不传递 | PROPAGATED 6.3判定向上传递',
    target_instance_id BIGINT NULL COMMENT 'PROPAGATED 时的传递终点严格上层祖先实例(run_instance.id)；其余为空',
    impact_reason TEXT NULL COMMENT 'NO_PROPAGATE 或 PROPAGATED 时影响范围判定的理由说明；DEFAULT_LOCAL 为空',
    regen_start_instance_id BIGINT NULL COMMENT '触发重新生成时被作废的原起点复合实例(run_instance.id)；仅判定不重建时为空',
    new_start_instance_id BIGINT NULL COMMENT '触发重新生成时新建的同槽位起点复合实例(run_instance.id)；仅判定不重建时为空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录时间',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_annotation_id_exec UNIQUE (id, execution_id),
    CONSTRAINT uk_run_annotation_exec_no UNIQUE (execution_id, annotation_no),
    CONSTRAINT uk_run_annotation_exec_doc UNIQUE (execution_id, material_doc_id),
    CONSTRAINT fk_run_annotation_execution FOREIGN KEY (execution_id) REFERENCES run_execution (id),
    CONSTRAINT fk_run_annotation_asking_inst FOREIGN KEY (asking_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT fk_run_annotation_problem FOREIGN KEY (problem_id, execution_id) REFERENCES run_problem (id, execution_id),
    CONSTRAINT fk_run_annotation_doc FOREIGN KEY (material_doc_id, execution_id) REFERENCES run_material_doc (id, execution_id),
    CONSTRAINT fk_run_annotation_target_inst FOREIGN KEY (target_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT fk_run_annotation_regen_start FOREIGN KEY (regen_start_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT fk_run_annotation_new_start FOREIGN KEY (new_start_instance_id, execution_id) REFERENCES run_instance (id, execution_id),
    CONSTRAINT chk_run_annotation_no CHECK (annotation_no >= 1),
    CONSTRAINT chk_run_annotation_impact CHECK (
        (impact_status = 'DEFAULT_LOCAL' AND target_instance_id IS NULL AND impact_reason IS NULL)
        OR (impact_status = 'NO_PROPAGATE' AND target_instance_id IS NULL AND impact_reason IS NOT NULL)
        OR (impact_status = 'PROPAGATED' AND target_instance_id IS NOT NULL AND impact_reason IS NOT NULL
            AND target_instance_id <> asking_instance_id)
    ),
    CONSTRAINT chk_run_annotation_regen_pair CHECK (
        (regen_start_instance_id IS NULL AND new_start_instance_id IS NULL)
        OR (regen_start_instance_id IS NOT NULL AND new_start_instance_id IS NOT NULL
            AND regen_start_instance_id <> new_start_instance_id)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人工引导回答注解记录(五、13，R3，R7)：只增不删，关联提问实例、问题、补充文档与影响范围终点';

CREATE TABLE run_annotation_evidence (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    annotation_id BIGINT NOT NULL COMMENT '所属人工注解(run_annotation.id)',
    execution_id BIGINT NOT NULL COMMENT '所属执行(run_execution.id)',
    seq INT NOT NULL COMMENT '上浮依据片段顺序，从1开始',
    material_doc_id BIGINT NOT NULL COMMENT '依据所在的用户补充素材文档(run_material_doc.id)',
    start_pos INT NOT NULL COMMENT '片段起始字符码点序号(>=1，含端点，一、3)',
    end_pos INT NOT NULL COMMENT '片段结束字符码点序号(>=start_pos，含端点，一、3)',
    PRIMARY KEY (id),
    CONSTRAINT uk_run_annotation_ev_seq UNIQUE (annotation_id, seq),
    CONSTRAINT fk_run_annotation_ev_ann FOREIGN KEY (annotation_id, execution_id) REFERENCES run_annotation (id, execution_id),
    CONSTRAINT fk_run_annotation_ev_doc FOREIGN KEY (material_doc_id, execution_id) REFERENCES run_material_doc (id, execution_id),
    CONSTRAINT chk_run_annotation_ev_seq CHECK (seq >= 1),
    CONSTRAINT chk_run_annotation_ev_range CHECK (start_pos >= 1 AND end_pos >= start_pos)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='影响范围判定向上传递的依据素材片段(一、3，五、13，R3，R7)';
```

2. **数据库约束与程序层职责边界及列宽机械读取约定**：
   - **数据库物理约束兜底**：同执行外键归属（提问实例、问题、补充文档、传递终点祖先、重建原起点与新建起点均属于同一 `execution_id`）、同一执行内注解序号 `(execution_id, annotation_no)` 唯一且 `>= 1`、同一份补充文档最多绑定一条人工注解 `uk_run_annotation_exec_doc`、`impact_status` 三态与 `target_instance_id` / `impact_reason` 的非空互斥及 `target_instance_id <> asking_instance_id`、`regen_start_instance_id` 与 `new_start_instance_id` 成对同时为空或同时非空且互不相等、依据片段 `seq >= 1` 与 `1 <= start_pos <= end_pos`。
   - **程序层核对兜底**：`material_doc_id` 对应文档 `source == 'USER_SUPPLEMENT'`（`"用户补充"`）、`asking_instance_id` 为业务 `COMPOSITE` 实例且 `asking_field_ident` 为其已声明字段、`target_instance_id` 为 `asking_instance_id` 沿 `parent_instance_id` 向上的严格业务复合祖先、`run_annotation_evidence` 仅在 `impact_status = 'PROPAGATED'` 时非空写入且 `material_doc_id` 等于父注解 `material_doc_id`、`end_pos <= char_count`。
   - **列宽机械读取**：Python 参考实现从本小节上述 SQL 代码块机械解析 `run_annotation` 的 `VARCHAR(N)` 列宽（`asking_field_ident: 128`、`impact_status: 24`），不在脚本中硬编码魔法数字。

#### （三）第 D 级运行态（`Level D: GuideRuntime`）前后状态快照与十一项强不变量

1. **运行态四级隔离（既有三级快照零变化）**：
   - `Level A`（`5.1`，`V5`–`V11`，导出 6 键）、`Level B`（`5.2`–`5.6` 及本阶段新增 `unit.lookup`，`V5`–`V12`，前置允许 10 键 / 导出 9 键）、`Level C`（`5.8` `unit.reconstruct`、`run.execute`、`run.resume`，`V5`–`V13`，前置允许 11 键 / 导出 10 键）保持原有前置键集合与导出快照键序不变；
   - **`Level D`（`GuideRuntime`，覆盖 `V5`–`V14`）**：专用于步骤 `6.2`–`6.4` 的 6 个新增能力（`unit.guide_question`、`run.answer_local`、`run.mark_missing_temp`、`unit.impact_scope`、`run.answer_with_impact`、`run.confirm_missing_temp`）：
     - 前置 `input.state` 允许 12 键：在 `Level C` 11 键基础上增加可选键 `"annotations"`（省略时默认 `[]`）；
     - `export_state()` 固定导出 11 键序：`["library", "allocated_ids", "executions", "material_docs", "instances", "problems", "unassigned", "annotations", "model_instances", "ai_cache", "ai_call_logs"]`（按 `execution_id` 声明顺序及 `annotation_no` 升序排列）。
2. **单条人工注解快照 `AnnotationSnapshot` 固定键序与条件键**：
   - 完整键序：`["annotation_id", "annotation_no", "execution_id", "asking_instance_id", "asking_position", "asking_field", "problem_id", "material_doc", "question_text", "impact_status", "target_instance_id"?, "target_position"?, "evidence_positions"?, "impact_reason"?, "regen_start_instance_id"?, "new_start_instance_id"?]`（其中 `annotation_id` 为 `"a" + str(annotation_no)`）；
   - 条件键出现充要条件：
     - `target_instance_id`、`target_position`、`evidence_positions`：**当且仅当** `impact_status == "PROPAGATED"` 时同时出现（`evidence_positions` 为长度 `>= 1` 的带 `起~止` 素材位置数组，每项文档标识均等于 `material_doc`）；
     - `impact_reason`：**当且仅当** `impact_status in ("NO_PROPAGATE", "PROPAGATED")` 时出现（`DEFAULT_LOCAL` 时省略）；
     - `regen_start_instance_id`、`new_start_instance_id`：**当且仅当**已触发实例重新生成时成对同时出现（`unit.impact_scope` 仅判定不重建时成对省略；出现时 `regen_start_instance_id` 必等于 `target_instance_id`［当 `PROPAGATED`］或 `asking_instance_id`［当 `DEFAULT_LOCAL` / `NO_PROPAGATE`］，且 `new_start_instance_id != regen_start_instance_id`）。
   - 前置 `state.annotations` 跨表一致性核对（不合法抛 `CaseStateError`）：核对 `execution_id` 存在且状态非 `"已创建"` / `"已就绪"`、同执行 `annotation_no` 从 `1` 连续递增且 `annotation_id == f"a{annotation_no}"`、`asking_instance_id` 为同执行业务 `COMPOSITE` 实例且 `asking_position` 与派生位置一致、`asking_field` 为该类型声明字段且不超过列宽、`problem_id` 同执行存在、`material_doc` 为同执行无起止整份文档且 `source == "用户补充"` 并满足 `(execution_id, material_doc)` 唯一、`PROPAGATED` 时 `target_instance_id` 为 `asking_instance_id` 沿 `parent_instance_id` 的严格上层业务复合祖先且 `evidence_positions` 在 `material_doc` 字符数范围内合法、出现 `regen_start_instance_id` 时原起点已 `voided == true` 且同执行存在 `new_start_instance_id`。
3. **运行态后状态十一项强不变量（`verify_post_state` 机械核对）**：
   在第三节第 9 小节（四）既有 1–10 项强不变量基础上扩展覆盖阶段 6 全部运行态能力并新增第 11 项：
   1. **只读配置守恒**：`after["library"] == before["library"]` 且 `after["model_instances"] == before["model_instances"]`；`unit.guide_question` 对 `executions`、`material_docs`、`instances`、`problems`、`unassigned`、`annotations` 完全只读（仅新增当次 `"生成引导问题"` 的 `ai_cache` 与 `ai_call_logs`）；
   2. **报错回滚守恒**：所有第 `0`–`2` 层格式/词法错误、第 `3` 层前置守卫错误（含 `NO_GUIDANCE_PENDING`、`PROBLEM_NOT_AWAITING_GUIDE`、`MISSING_CONFIRMATION_STALE`）、`FAKE_AI_NO_MATCH` 与 `STORAGE_CONFLICT` 严格满足 `after == before`；仅调用期 `AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID` 回滚全部业务运行表（含 `annotations`）并保留已发生的 AI 调用日志与成功步缓存；
   3. **单调追加与不可篡改守恒（`R1`、`R4`、`R7`、`G3` 扩展注解守恒）**：除既有 `allocated_ids`、`material_docs`、`problems`、`ai_cache`、`ai_call_logs` 单调追加外，在 `Level D` 下 `before["annotations"]` 必须按 `(execution_id, annotation_no)` 原样保留在 `after["annotations"]` 前缀中不被删除或修改；`unit.guide_question`、`run.mark_missing_temp`、`run.confirm_missing_temp` 满足 `after["annotations"] == before["annotations"]`；`unit.impact_scope`、`run.answer_local`、`run.answer_with_impact` 成功返回时在目标执行末尾恰好新增 `1` 条注解且与 `ok["annotation"]` 逐字一致；第 7 层能力 `unit.lookup`、`unit.guide_question`、`unit.impact_scope` 绝不修改 `executions` 与 `material_docs`；
   4. **已完成实例 `G4` 不可变与作废元数据完整**：既有已作废或已完成（除作为上层祖先因下层重建切回 `"处理中"` 外）的实例满足 `G4`；`run.mark_missing_temp` 因记为暂缺或下游暂缺级联而作废旧复合子实例/列表项叶子节点时，`voided_by` 统一指向该字段所属活跃宿主复合实例且带非空合法 `void_reason`；
   5. **未确认列表零脏项（`G1`）**与 6. **零作废引用（`G2`）**：全量保持成立；
   7. **实例完成与 `G4` 封板守恒扩展**：除 `run.confirm_missing_temp`（`decision == "确认完成"`）外，任何新变为 `"已完成"` 的活跃复合实例自身全部字段必为 `"已确认"` 且所有活跃直接下层复合子实例均为 `"已完成"`；在 `run.confirm_missing_temp` 且 `decision == "确认完成"` 时，目标执行活跃树上全部活跃业务复合实例均封板为 `"已完成"`，每个字段状态属于 `{"已确认", "暂缺"}`（全树至少含 `1` 个 `"暂缺"` 字段，且各 `"暂缺"` 字段的 `provided_by`、`provide_when` 与 `before` 逐字一致）；`decision == "放弃"` 时 `after["instances"] == before["instances"]`；
   8. **执行结束判定状态机守恒扩展（覆盖 `6.4` 三分支）**：记本执行未结阻塞问题为 `outcome is None` 且 `problem_id` 未被任何同执行问题 `cause_problem_id` 接替的问题记录（`run.answer_local` 与 `run.answer_with_impact` 在重建收敛后对本次被作废子树内原有的全部未结用户问题统一完成 `cause_problem_id` 接替或 `"用户补充解决"` 结案，库中绝不残留宿主已作废的悬空未结问题）。对第 8 层推进能力（`run.execute`、`run.resume`、`run.answer_local`、`run.answer_with_impact`、`run.mark_missing_temp`）正常返回后：
      - 活跃树无 `"待处理"`、`"待引导"`、`"受阻"`、`"暂缺"` 字段（活跃根 `"已完成"` 且无未结阻塞问题）$\Rightarrow$ `execution` 必为 `status = "已结束", outcome = "完成"`；
      - 活跃树无 `"待处理"` 与 `"待引导"` 字段（且无未结阻塞问题），但存在至少 `1` 个 `"受阻"` 字段 $\Rightarrow$ `execution` 必为 `status = "已结束", outcome = "未完成"`；
      - 其余情况（含 `"待引导"` 字段，或无 `"待处理"`/`"待引导"`/`"受阻"` 但含 `"暂缺"` 字段）$\Rightarrow$ `execution` 必保持 `status = "执行中"`（无 `outcome`）。
      对 `run.confirm_missing_temp`：`decision == "确认完成"` $\Rightarrow$ `status = "已结束", outcome = "完成"`；`decision == "放弃"` $\Rightarrow$ `status = "已结束", outcome = "未完成"`；
   9. **输出与库表同源一致扩展**：`unit.lookup` 的 `ok["instance"]` 与新增 `ok["problems"]` 切片、`unit.impact_scope` 的 `ok["annotation"]`（等于目标执行末尾新增注解）、新增 4 个 `Level D` 第 8 层能力的 `ok["instances"]` / `ok["problems"]` / `ok["unassigned"]` / `ok["annotations"]`（及 `ok["annotation"]` 或 `ok["problem"]`）分别与 `after` 导出快照按目标 `execution_id` 过滤后的结果逐字一致；且 `run.execute`、`run.resume`、`run.answer_local`、`run.mark_missing_temp`、`run.answer_with_impact`、`run.confirm_missing_temp` 的 `ok["rendered_root"]` 均与在 `after` 状态上同源调用 `unit.render(root_instance_id)` 的 `rendered` 逐字一致；
   10. **未归属收敛完整扩展**：在 `run.execute`、`run.resume`、`run.answer_local`、`run.mark_missing_temp`、`run.answer_with_impact`、`run.confirm_missing_temp` 正常返回且活跃树无 `"待处理"` 字段时，所有活跃实例上的 `after["unassigned"]` 记录均已收敛为 `"已消去"` 或 `"已上报"`（无悬空 `"待汇总"`）；
   11. **`暂缺` 字段结构与依赖级联守恒**：活跃树上任意 `status == "暂缺"` 的字段必不携带非空提取结果（单值无 `result`、列表 `items == []`），且必携带合法无双引号普通文本 `provided_by` 与 `provide_when`；在第 8 层推进能力正常返回后，活跃树上不存在“全部前置依赖已脱离 `待处理`/`待引导`/`受阻` 且被至少一条 `暂缺` 依赖阻塞，但自身仍处于 `待处理` 或 `已确认`”的漏级联字段。

#### （四）阶段 6 新增 5 类 AI 调用契约与复合多段 `quotes` 向后兼容扩展

1. **阶段 6 新增 `5` 类 AI 调用固定输入输出契约表**（连同阶段 5 既有 `8` 类，共 `13` 类已实现调用；阶段 7 的 `4` 类动态类型与收敛调用继续报 `AI_CALL_KIND_UNSUPPORTED`）：

| # | `call_kind`（类别 / 日志位置） | `input` 固定键序与第 `2` 层约束（不符报 `FORMAT_VALUE_INVALID`） | `output` 固定键序与调用期约束（不符报 `AI_OUTPUT_INVALID`） | 缓存指纹抹除 `[实例标识] → [*]` 范围与跨执行行为 |
|---|---|---|---|---|
| 9 | `"回查核验（归属）"`（`6.1`，判断类，字段级 `f"{inst_pos}/{field}"`） | `["filled_fields", "candidate_quote", "sibling_items"]`<br>• `filled_fields`：`[{"name": 合法普通文本, "value": 统一编码值}, …]`（允许 `[]`，`name` 互不重复）<br>• `candidate_quote`：合法非空引文串（长度 `>= 1`，无 `\u0000`）<br>• `sibling_items`：`[{"fields": [{"name", "value"}, …]}, …]`（允许 `[]`，每项 `fields` 允许 `[]` 且内部 `name` 互不重复） | `["conclusion", "reason"]`<br>• `conclusion`：`"是"` \| `"否"`<br>• `reason`：合法普通文本（非空白、无英文双引号、无控制字符） | `filled_fields[*].value` 与 `sibling_items[*].fields[*].value`（字符串或字符串数组逐元素） |
| 10 | `"推断"`（`6.1`，生成类，字段级 `f"{inst_pos}/{field}"`） | • 抽取型（无 `options`）：`["materials", "field", "params", "prior_fields"]`（`materials` 非空有效正文数组；`field` 为 `["name", "description", "type"]`，`type` 为 `["base", "options"?, "options_ordered"?, "min_value"?, "max_value"?]`，与 `"抽取"` 同构；`params`、`prior_fields` 为名值数组，允许 `[]`，内部及两数组间 `name` 均互不重复）<br>• 选择型（含 `options`）：`["materials", "field", "options", "params", "prior_fields"]`（`field` 为 `["name", "description"]`；`options` 与 `"选择"` 同构：去重普通文本数组或 `1..m` 连续 `[{"key", "label"}, …]`） | • 未推断出：`["found", "result"]`（`found === false`、`result === "没有"`）<br>• 推断成功（抽取型）：`["found", "value", "basis_fields", "evidence_quotes", "reasoning"]`（`found === true`；`value` 非空白无控制字符；`basis_fields` 去重普通文本数组、允许 `[]`，跨输入核对每项必须属于 `params[*].name ∪ prior_fields[*].name`；`evidence_quotes` 非空引文数组 `len >= 1`，第 7/8 层在 `inst.materials` 内逐条唯一定位；`reasoning` 非空白无控制字符文本，允许双引号）<br>• 推断成功（选择型）：`["found", "selected", "basis_fields", "evidence_quotes", "reasoning"]`（`selected` 必须属于 `options` 允许值或 `key` 集合，其余同抽取型） | `params[*].value`、`prior_fields[*].value` 及对象型 `options[*].label`（字符串或字符串数组逐元素） |
| 11 | `"推断核验"`（`6.1`，判断类，字段级 `f"{inst_pos}/{field}"`） | `["field", "inferred_value", "basis_fields", "evidence_quotes", "reasoning"]`<br>• `field`：`["name", "description"]`（合法普通文本）<br>• `inferred_value`：非空白无控制字符字符串（引用字段传被选目标项的顶层统一编码值）<br>• `basis_fields`：`[{"name", "value"}, …]`（按 `"推断"` 输出 `basis_fields` 顺序投影，允许 `[]`，`name` 互不重复）<br>• `evidence_quotes`：非空合法引文数组（`len >= 1`）<br>• `reasoning`：非空白无控制字符文本（允许双引号） | `["conclusion", "reason"]`<br>• `conclusion`：`"是"` \| `"否"`<br>• `reason`：合法普通文本（非空白、无英文双引号、无控制字符） | `inferred_value`（若为位置字符串）与 `basis_fields[*].value`（字符串或字符串数组逐元素） |
| 12 | `"生成引导问题"`（`6.2`，生成类，字段级 `f"{asking_pos}/{field}"`） | `["problem", "field", "asked_questions"]`<br>• `problem`：`["kind", "position", "candidate_sources"?, "found_at", "reason"]`（与 `previous_problem` 同构，且 `kind` 必须属于交给用户的阻塞填写问题种类 `{"缺失", "来源不成立", "不清楚", "矛盾", "遗漏", "未列全"}`）<br>• `field`：`fill_mode === "抽取"` 时为 `["name", "description"?, "fill_mode", "type"?]`（带 `type` 时 `type` 为 `{"base": <6种内置值类型>}` 且必含 `description`；静态复合/列表或 `0` 候选目标自动降级的引用字段省略 `type`）；`fill_mode === "选择"` 时为 `["name", "description", "fill_mode", "options"]`（`options` 与 `"选择"` 同构）<br>• `asked_questions`：非空白无控制字符字符串数组（允许 `[]`） | • `fill_mode === "抽取"`：`["question"]`（`question` 非空白无控制字符文本，允许双引号；禁带 `options`）<br>• `fill_mode === "选择"`：`["question", "options"]`（`question` 非空白无控制字符；跨输入核对输出 `options` 必须与 `input.field.options` **逐项完全相等**，篡改、增删或重排一律判 `AI_OUTPUT_INVALID`） | `problem.position`、`problem.found_at`（若为 `dyn/…`）及对象型 `field.options[*].label` |
| 13 | `"影响范围判定"`（`6.3`，判断类，实例级 `asking_pos`） | `["annotation_text", "question_text", "instances"]`<br>• `annotation_text`：合法素材文档正文（`strip` 非空且无 `\u0000`）<br>• `question_text`：非空白无控制字符文本<br>• `instances`：非空数组 `[inst_0, …, inst_d]`（`len >= 1`），每项 `["position", "type_name", "type_description"?, "rendered_sentence"]`（`position` 为复合实例/根级 `lex.instance_position`，即末段若存在必带 `[id]`；`type_name`、`type_description` 为合法普通文本；`rendered_sentence` 非空白无控制字符）；当 `len >= 2` 时，每层 `instances[i].position`（`i >= 1`）必须为 `instances[i-1].position` 的**严格上层实例位置前缀** | • 不传递：`["propagate", "reason"]`（`propagate === false`，`reason` 为合法普通文本）<br>• 向上传递：`["propagate", "target_position", "evidence_quotes", "reason"]`（`propagate === true`；`target_position` 为复合实例级 `lex.instance_position`，跨输入核对要求 `len(input.instances) >= 2` 且 `target_position` 必须属于 `input.instances[1:]` 位置集合，指向 `instances[0]` 自身或链外位置均判 `AI_OUTPUT_INVALID`；`evidence_quotes` 为非空引文数组 `len >= 1`，第 7/8 层在 `[answer_doc]` 内逐条唯一定位；`reason` 为合法普通文本） | 指纹抹除 `instances[*].position` 中的 `[id] → [*]`。<br>**跨执行 `ai_cache` 终点重绑定**：命中缓存且 `cached.output.propagate === true` 时，按去标识路径在当次 `real_input.instances[1:]` 中唯一匹配同深度祖先条目，将返回输出拷贝与当次 `ai_call_log.reply` 中的 `target_position` 重绑定为该祖先的当次真实 `position`（`ai_cache` 原缓存条目保持只读不变），再执行后置定位校验 |

2. **复合多段 `quotes` 向后兼容契约（步骤 `6.3`，单段 `"quote"` 路径保持原有 JSON 序列化与 SHA-256 指纹零变化）**：
   - **`"定位出处"` 输出（`found === true`）**：支持 `["found", "quote"]` 与 `["found", "quotes"]` 二选一互斥（`quotes` 为长度 `>= 1` 的合法非空引文串数组；同时含 `quote` 与 `quotes`、两者皆缺或 `quotes == []` 均报 `AI_OUTPUT_INVALID`）。第 7/8 层在 `inst.materials` 内逐段唯一定位为 `[pos_1, …, pos_m]`，若 `m >= 2` 且存在重复 `material_position`（同文档同 `起~止`）报 `AI_OUTPUT_INVALID`；按序传入子实例 `materials` 与父字段 `source.materials`；只要任一段落在 `source == "用户补充"` 的文档上，`source.kind` 即记为 `"用户补充"`，否则记为 `"原文"`。
   - **`"列项"` 输出 `items[*]`**：每项支持 `{"quote": "…"}` 与 `{"quotes": ["…", …]}`（`len >= 1`）二选一互斥，同一列表内允许不同项混排使用单段 `"quote"`（如未受影响的原兄弟项，100% 保持原素材与 `ai_cache` 命中）与多段 `"quotes"`（如跨原文档与用户补充文档合并派发的受影响项）；同一项内定位出的多段 `material_position` 不得重复（重复报 `AI_OUTPUT_INVALID`）。静态复合列表中每项子实例接收该项自身的定位区间列表并原样记入父列表项 `source.materials`；若值列表或引用列表在某项使用多段 `"quotes"`，则将该项各段原文切片按 `"\n"` 拼接作为第 `3` 步单值 `"抽取"` / `"选择"` 的 `materials`（`[joined_slice]`）并以该项区间列表为定位 `scope`，最终落地第 `3` 步单段 `"quote"` 定位出的单个 `[sub_pos]` 出处（与值/引用自然语言校验单段 `{"value", "quote"}` 契约一致）。
   - **`"列全核验"` 输入 `items[*]`**：每项支持 `["index", "quote"]`（当对应 `"列项"` 项为 `"quote"`）与 `["index", "quotes"]`（当对应 `"列项"` 项为 `"quotes"`，非空引文数组）二选一互斥。
   - **`"字段校验（自然语言）"` 输入 `current`**：支持四种互斥形态：`{"value", "quote"}`（值/引用单值及每项，或复合子实例完结落地后的单值及每项——复合完结后多段出处取首段切片为 `quote`，连同渲染整句 `value`）、`{"quote"}`（进入子实例前的单段复合单值/每项）、`{"quotes"}`（进入子实例前的多段复合单值/每项）、`{"items": […]}`（`整体` 范围：非空时元素要么全带 `"value"` 即 `{"value", "quote"}`，要么全不带 `"value"` 即各自二选一为 `{"quote"}` 或 `{"quotes"}`）；进入子实例前的复合字段 `{本字段}` 绑定在多段时按 `"\n".join(quotes)` 编码（`整体` 校验每项先按 `"\n".join` 编码再组成字符串数组；此时 `current` 不含 `"value"` 键，`bindings[*].value` 允许含换行符的非空白无 `\u0000` 引文拼接文本）。

#### （五）第 7 层新增运行单元能力（`unit.lookup`、`unit.guide_question`、`unit.impact_scope`）输入输出与错误码契约

1. **`unit.lookup`（步骤 `6.1`，运行态：`Level B`）**：
   - **语义**：对处于 `"处理中"` 的活跃业务复合实例 `instance_id` 上的 `"待处理"` **单值必填内置值字段**或**单值必填引用字段** `field`（其余字段形态报 `FIELD_KIND_MISMATCH`；依赖未就绪报 `DEPENDENCY_NOT_READY`；省略 `params` 且目标实例为非根活跃子实例、活跃根无未绑定入口参数时自动沿活跃祖先链推导传参），完整执行《元逻辑》第五章第 5 节三步查找链：
     1. **本实例提取/选择**：若被引用目标列表已确认为 `0` 项空列表，直接记 `"缺失"` 交用户置 `"待引导"`（不调 AI、不回查、不推断）；否则在 `inst.materials` 上执行 `"抽取"` 或 `"选择"`（提取到值但字面量类型检查或即时字段校验不通过时，除相对时间无法比较免重试直交用户外，携带 `previous_problem` 自动重试 `1` 次；重试仍因类型/校验不通过则直交用户；初次或重试第 `2` 轮返回 `found: false` 时记 `"缺失"` 问题 `p_cur` 进入第 `2` 步逐层回查）；
     2. **自近向远逐层祖先回查**：自直接活跃父实例起沿 `parent_instance_id` 逐层向上至活跃根实例（根实例自身无祖先，直接入第 `3` 步）：
        - **微契约 ①（空素材祖先跳过）**：若祖先 `anc.materials` 为空（`[]`），不发起 AI 调用，直接为 `p_cur` 追加步骤 `("回查", "祖先实例 <anc_pos> 无素材，跳过该层回查")` 并继续向上；
        - 在 `anc.materials` 上调用 `"抽取"` 或 `"选择"`（不带 `previous_problem`，`params` 与 `prior_fields` 仍取待填实例 `inst` 自身的完结就绪参数与 `S4` 前序字段）：`found: false` 时为 `p_cur` 追加步骤 `("回查", "在祖先实例 <anc_pos> 素材中未找到")` 继续向上；`found: true` 时若 `quote` 在 `anc.materials` 中匹配 `0` 处报 `AI_OUTPUT_INVALID`，匹配 `>= 1` 处（按 `anc.materials` 顺序去重区间列表 `matched_positions`）依次执行三项回查核验：
          - **核验 ① 唯一（机械）**：`len(matched_positions) >= 2` 时新建 `"来源不成立"` 问题 `p_next`（`found_at = {"kind": "核验", "name": "回查核验"}`，`judgment = {"kind": "判断", "conclusion": "不唯一", "evidence": matched_positions, "reason": "回查引文在祖先实例 <anc_pos> 素材中出现多处，无法唯一定位"}`，`cause_problem_id = p_cur.problem_id`），为 `p_cur` 追加步骤 `("回查", "在祖先实例 <anc_pos> 回查引文不唯一，引出问题 <p_next>")`，令 `p_cur = p_next` 继续向上；
          - **核验 ② 未被占用（机械）**：取唯一 `cand_pos = matched_positions[0]`，检查是否与 `anc -> … -> inst` 路径各层复合列表中除本分支外其余活跃兄弟项已占用的出处区间（父列表项 `source.materials` $\cup$ 兄弟活跃实例 `inst.materials`）存在同文档闭区间重叠（`max(s1, s2) <= min(e1, e2)`）；重叠时新建 `"来源不成立"` 问题 `p_next`（`conclusion = "已被占用"`，`evidence = [cand_pos]`，`cause_problem_id = p_cur.problem_id`），为 `p_cur` 追加步骤 `"回查"`，令 `p_cur = p_next` 继续向上；
          - **核验 ③ 归属（AI，微契约 ②）**：调用 `"回查核验（归属）"`——`filled_fields` 按本实例 `inst` 的 `S4` 顺序收集全部满足 `is_field_value_ready(inst, fid)` 的字段；`sibling_items` 在 `anc -> … -> inst` 向下路径上固定选取**离 `inst` 最近的一层复合列表**（自 `inst` 向上回溯至 `anc` 遇到的首个 `item_seq is not None` 层级；无复合列表时为 `[]`），按 `item_seq` 升序遍历除本分支外的其余活跃兄弟复合实例 `sib_inst`，每项 `fields` 按 `sib_inst` 的 `S4` 顺序收集全部满足 `is_field_value_ready` 的字段；`conclusion == "否"` 时新建 `"来源不成立"` 问题 `p_next`（`conclusion = "归属不符"`，`evidence = [cand_pos]`，`reason` 取 AI 理由，`cause_problem_id = p_cur.problem_id`），为 `p_cur` 追加步骤 `"回查"`，令 `p_cur = p_next` 继续向上；
        - **核验通过后的类型与即时校验（微契约 ④ 前半）**：执行即时自然语言 `field_check` 时 `current` 传 `{"value": cur_encoded, "quote": cand_quote}`，其 `evidence_quotes` 定位 `scope` 取 `inst.materials` 现有位置与 `cand_pos` 的保序去重并集；若字面量类型检查或即时字段校验不通过，不并入素材、不上报 `"派发不足"`，新建 `"不清楚"` 问题 `p_next`（`cause_problem_id = p_cur.problem_id`），为 `p_cur` 追加步骤 `"回查"`，令 `p_cur = p_next` 继续向上；若全部通过，当 `cand_pos` 尚未在 `inst.materials` 中时以 `source = "回查并入"` 并入 `inst.materials`，落库字段值（`source = {"kind": "原文（回查）", "materials": [cand_pos]}`，`status = "已确认"`），为 `p_cur` 追加步骤 `("回查", "在祖先实例 <anc_pos> 回查并通过核验，已并入素材采用")` 并 `prob.resolve(p_cur, action="自动解决")`，同时 `prob.record(kind="派发不足", position=field_pos, found_at={"kind": "核验", "name": "回查核验"}, judgment={"kind": "判断", "conclusion": "派发不足", "evidence": [cand_pos], "reason": "本实例所需素材留在祖先实例 <anc_pos> 未向下派发"}, cause_problem_id=p_cur.problem_id)`（建单即终局 `hand_to = "设计", outcome = "已交给设计"`），返回 `resolution = "原文（回查）"`；
     3. **单次推断与推断核验（微契约 ③ 与 ④ 后半）**：全部祖先回查未果后，在 `inst.materials` 上执行 `1` 次 `"推断"`——`params` 按参数声明序收集满足 `is_param_value_ready` 的参数，`prior_fields` 固定按 `S4` 顺序收集本实例**除目标字段外全部满足 `is_field_value_ready` 的已填字段**。`found: false` 时为 `p_cur` 追加 `("推断", "本实例现有素材与字段无法推断出该字段的值")` 与 `("交给用户", "回查与推断均未找到内容，转交用户引导补充")` 并按 `"交给用户"` 置 `"待引导"`；`found: true` 时在 `inst.materials` 内逐条唯一定位 `evidence_quotes` 得去重保序 `ev_positions` 并调用 `"推断核验"`：`conclusion == "否"` 时新建 `"来源不成立"` `p_next`（`found_at = {"kind": "核验", "name": "推断核验"}`，`conclusion = "推断不成立"`，`evidence = ev_positions`）直交用户；`conclusion == "是"` 时做字面量类型检查与即时字段校验（自然语言 `field_check` 无论即时或延后均统一传 `current = {"value": cur_encoded, "quote": evidence_quotes[0]}`，定位 `scope` 为 `inst.materials`），不通过时新建 `"不清楚"` `p_next` 不做二次推断直交用户；全部通过时将 `basis_fields` 按序逆向映射为去重保序 `basis_positions`（本实例已填字段映射为 `f"{inst_pos}/{other_fid}"`；依据参数若有活跃父传参链则沿父 `arguments` 追溯至源活跃实例字段位置，直传 `params` 时映射为对应活跃实例/列表项位置，纯字面量参数无实例位置跳过），落库字段值（`source = {"kind": "推断", "basis_positions": basis_positions, "materials": ev_positions}`，`status = "已确认"`），为 `p_cur` 追加 `("推断", "推断并通过核验，已采用推断值")` 并 `prob.resolve(p_cur, action="自动解决")`，返回 `resolution = "推断"`。
   - **`ok` 固定键序**：`["instance", "resolution", "deferred_checks", "problems"]`（`resolution` 取 `"原文"` | `"用户补充"` | `"原文（回查）"` | `"推断"` | `"待引导"`）。
2. **`unit.guide_question`（步骤 `6.2`，运行态：`Level D`）**：
   - **按实例 `S4` 字段交织深入子实例的前序问题选择**：在 `"执行中"` 的执行活跃树上，从活跃根实例开始递归遍历：对当前活跃业务复合实例 `inst`，按 `S4` `field_order` 依次访问每个字段 `fid`——① 先检查锚点 `f"{inst_pos}/{fid}"` 上是否存在活跃未结 `"待引导"` 问题（字段级问题直接锚定在 `p.position`；宿主为 `inst` 的实例级未结 `"待引导"` 问题锚定在其当前关联 `"待引导"` 字段序列 `F(p) = [f_1, …, f_m]`［按 `S4` 序过滤宿主当前仍处 `"待引导"` 的关联字段］的首个字段 `f"{inst_pos}/{f_1}"` 上；同一锚点并列时**字段级问题优先于实例级问题**，同级并列按 `problem_no` 升序）；② 若 `fid` 已绑定活跃复合单值子实例或活跃复合列表项 `1..k`，**立即按 `1..k` 递归深入遍历子实例**，子实例子树遍历完毕后才进入 `inst` 的下一个 `S4` 字段（确保 `team -> members[1] -> members[2] -> leader` 的位置次序严格成立）；全树无任何活跃未结 `"待引导"` 问题时报 `NO_GUIDANCE_PENDING`。
   - **`cause_problem_id` 谱系轮询与 `0` 候选引用降级开放题**：对选定问题 `p*`（当前待引导字段序列 `F(p*) = [f_1, …, f_m]`），沿 `cause_problem_id` 反向追溯完整问题谱系链 `chain_ids`，按 `annotation_no` 升序收集本执行 `problem_id in chain_ids` 的全部历史人工注解：将全部历史 `question_text` 记为 `asked_questions`；提取其中 `asking_field in F(p*)` 的已问字段序列，按 `F(p*)` 循环轮询选取当前轮次尚未问过的首个字段（若 `F(p*)` 全部 `m` 个字段在本轮均已问过仍未消除，则回绕重置新轮次选 `f_1`）。当选定字段为引用字段但当前活跃候选目标列表为 `0` 项时，自动降级为 `fill_mode = "抽取"` 开放题（输入 `field` 省略 `type` 与 `options`，返回 `ok` 省略 `options`）；否则按字段 `fill_mode` 调用 `"生成引导问题"` AI 返回提问结果（零业务表写操作）。
   - **`ok` 固定键序**：`["execution_id", "problem_id", "asking_instance_id", "asking_position", "asking_field", "fill_mode", "asked_questions", "question", "options"?]`（仅 `fill_mode == "选择"` 时含 `"options"`）。
3. **`unit.impact_scope`（步骤 `6.3`，运行态：`Level D`）**：
   - **语义**：对处于 `"处理中"` 的活跃业务复合实例 `instance_id`、归属其上的活跃未结 `"待引导"` 问题 `problem_id`（不符报 `PROBLEM_NOT_AWAITING_GUIDE`）、同执行已登记且未被既有 `run_annotation` 占用的 `"用户补充"` 整份文档 `answer_doc`（带 `起~止` 或 `source != "用户补充"` 报 `FORMAT_VALUE_INVALID`，已被占用报 `STORAGE_CONFLICT`）及 `question_text`（可选 `asking_field`，省略时按上述谱系轮询选定），自 `asking_inst` 沿 `parent_instance_id` 向上构造活跃业务复合祖先链 `[asking_inst, …, active_root]` 调用 `"影响范围判定"` AI，在 `[answer_doc]` 内逐条唯一定位 `evidence_quotes`（找不到或匹配多处报 `AI_OUTPUT_INVALID`），落表 `run_annotation`（`NO_PROPAGATE` 或 `PROPAGATED`，不触发实例重建，省略 `regen_start_instance_id` 与 `new_start_instance_id`）。
   - **`ok` 固定键序**：`["annotation", "propagate", "regen_start_instance_id", "regen_start_position"]`（其中 `regen_start_instance_id` / `regen_start_position` 在 `propagate == true` 时指向 `target_instance_id`，`false` 时指向 `asking_instance_id`）。

#### （六）第 8 层新增与演进执行能力（`run.execute`/`run.resume` `6.1`–`6.4` 演进、`run.answer_local`、`run.mark_missing_temp`、`run.answer_with_impact`、`run.confirm_missing_temp`）输入输出与错误码契约

1. **`run.execute` 与 `run.resume` 的阶段 6 演进（保持 `Level C` 快照、请求体键、`ok` 6 键序与错误码集合零变化）**：
   - **第一阶段接入 `6.1` 查找链与 `五、4` 机械暂缺级联**：单值必填内置值/引用字段统一走 `6.1` 查找链；复合单值与复合列表支持 `6.3` 多段 `quotes` 派发；推进任意 `"待处理"` 字段前先经统一依赖三态/暂缺分类器核对入边——若仍有入边触及 `"待处理"` / `"待引导"` / `"受阻"` 则继续等待，若全部入边均已脱离三态且存在至少一条 `"暂缺"` 阻塞入边（含多段 `from_path` 及按值传参终点复合/引用子树无未决三态但含 `"暂缺"` 字段的情形，终点子树按字段交织前序遍历取首个 `"暂缺"` 字段说明；已确认为空的单值可选路径正常短路就绪不算暂缺阻塞），则按规范 `五、4` 第 2 步直接将该字段机械级联置为 `"暂缺"`（原样复制按 `plan.dependencies` 声明序首个阻塞 `"暂缺"` 字段的 `provided_by` 与 `provide_when`）并失效本实例及活跃祖先终态还原检查；
   - **跨层消费者检查与多层祖先下游增量作废重置**：某实例字段校验或类型校验失败判断能否原地局部重试/重抽时，除核查同实例后序依赖外，同步沿 `parent_instance_id` 向上核查各级活跃祖先在挂载字段之后的已触碰字段是否通过单段或多段 `from_path` 消费目标字段（已被上层消费时不走原地局部重抽）；一旦字段校验或类型校验失败导致字段转 `"待引导"`，除作废重置同实例 `S4` 后序受依赖字段外，沿活跃祖先链逐层向上增量作废并重置通过 `from_path` 依赖受波及字段的已落地后序字段（`voided_by` 指向对应宿主祖先实例），清除失效的已执行校验记录并标记祖先终态还原检查失效；
   - **第二阶段收敛后接入 `6.4` 三分支结束判定**：按本小节（三）不变量 8 的三分支规则自动流转为 `已结束 / 完成`、`已结束 / 未完成` 或保持 `执行中`。
2. **`run.answer_local`（步骤 `6.2`，运行态：`Level D`）与 `run.answer_with_impact`（步骤 `6.3`，运行态：`Level D`）**：
   - **输入与前置解析**：必填 `["execution_id", "question_text", "answer_text", "fake_ai"]`，可选 `["problem_id", "asking_field", "model_instance", "prompt_version"]`（未传 `problem_id` 单传 `asking_field` 报 `FORMAT_VALUE_INVALID`；省略 `problem_id` 时走与 `unit.guide_question` 同源的前序选择器 + 谱系轮询，指定 `problem_id` 时必须属于当前活跃未结 `"待引导"` 问题否则报 `PROBLEM_NOT_AWAITING_GUIDE`）；将 `answer_text` 登记为新文档 `answer_doc = src/d{doc_no}`（`source = "用户补充"`）并以 `"用户补充"` 并入 `asking_inst.materials`；
   - **重建起点差异**：
     - `run.answer_local`：不调 `"影响范围判定"`，直接以 `asking_inst` 为起点重新生成（`void_reason = "用户补充回答触发本实例重新生成"`），落表 `DEFAULT_LOCAL` 注解（含 `regen_start_instance_id = asking_inst.ident`、`new_start_instance_id`）；
     - `run.answer_with_impact`：调用 `"影响范围判定"` AI 并校验 `[answer_doc]` 内 `evidence_quotes` 唯一定位；`propagate == false` 时以 `asking_inst` 为起点重建并落表 `NO_PROPAGATE` 注解；`propagate == true` 时将 `answer_doc` 同步以 `"用户补充"` 并入严格上层终点祖先 `target_inst.materials`（若 `target_inst` 已 `"已完成"` 则切回 `"处理中"`），以 `target_inst` 为起点向下重建（`void_reason = "影响范围判定向上传递触发终点祖先重新生成"`）并落表 `PROPAGATED` 注解；
   - **全树推进与被作废子树全部未结用户问题的结构槽位结算**：驱动全树第一、二阶段推进收敛后，以从根向下的 `((parent_field, item_seq), …)` 结构槽位路径定义复合实例“同槽位”（根为 `()`，严格保留复合列表项 `item_seq`）。收集本次被作废子树内原有的全部未结用户问题（先排当次回答针对的 `p_orig`，再按 `problem_no` 升序排并存的其余 `p_other`），逐一在当次于新活跃树**同一结构槽位**上新产生的未认领未结 `"待引导"` 问题链首（`p_new_root.cause_problem_id is None`，按 `problem_no` 升序）中一对一匹配接替者（字段级旧问题优先匹配同字段新链首，仅 `p_orig` 在同槽位无其他旧问题竞争该新字段时允许回退匹配同槽位跨字段新链首；实例级旧问题优先匹配同 `kind` 实例级新链首、次选同槽位字段级新链首）：匹配到 `p_new_root` 时设 `p_new_root.cause_problem_id = p_old.problem_id` 并为 `p_old` 追加步骤 `("用户补充", "用户补充回答后重新生成，仍有待引导问题 <p_new_root>")`；未匹配到（问题已消除）时为 `p_old` 追加步骤 `("用户补充解决", "用户补充回答后重新生成，问题已消除")` 并调用 `prob.resolve(p_old, action="用户补充解决")`（置 `outcome = "已解决（用户补充）"`），最后执行 `6.4` 三分支结束判定；
   - **`ok` 固定键序**：`["execution", "annotation", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]`。
3. **`run.mark_missing_temp`（步骤 `6.2`，运行态：`Level D`）**：
   - **语义**：对目标未结 `"待引导"` 问题 `p_target` 及其宿主实例 `host_inst` 当前关联的全部 `"待引导"` 字段 `F(p_target)`（按 `S4` 序）整单记为暂缺：先作废 `F(p_target)` 已有的旧复合子实例/列表项叶子节点（`void_reason = "字段记为暂缺而作废旧节点"`，`voided_by = host_inst.ident`）并清空旧提取结果，为 `p_target` 追加步骤 `"记为暂缺"` 并调用 `prob.resolve(action="记为暂缺", involved_fields=…, provided_by=…, provide_when=…)`；随即沿活跃树 `plan.dependencies` 与父子传参边执行机械不动点暂缺级联（已有旧子节点/提取值的下游受阻塞字段先以 `void_reason = "因上游字段暂缺级联而作废"`、`voided_by = owner_inst.ident` 作废清空，再原样复制首个阻塞 `"暂缺"` 入边的 `provided_by` 与 `provide_when` 置 `"暂缺"`，不拼接前缀），推进其余就绪分支与终态 `"还原检查"`（排除 `"暂缺"` 字段），最后执行 `6.4` 三分支结束判定；
   - **`ok` 固定键序**：`["execution", "problem", "missing_fields", "deferred_checks", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]`（`missing_fields` 按实例 `S4` 字段交织深入子实例的前序遍历排列；`deferred_checks` 按活跃实例前序遍历［每实例内先 `S4` 已确认非空字段的暂缓 `field_checks`、后 `1..k` 暂缓 `type_checks`］首次出现顺序保序去重列出全部因 `"暂缺"` 未能判定的校验定义位置 `at`）。
4. **`run.confirm_missing_temp`（步骤 `6.4`，运行态：`Level D`）**：
   - **语义**：门卫检查目标执行处于 `"执行中"`，存在活跃根实例，活跃树无 `"待处理"`、`"待引导"`、`"受阻"` 字段且无未结问题，全部活跃业务复合实例均已完成终态 `"还原检查"`，且全树至少含 `1` 个 `"暂缺"` 字段（不满足报 `EXECUTION_STATE_INVALID`）；计算活跃树真实的 `actual_missing_fields` 与因 `"暂缺"` 暂缓的 `actual_deferred_checks` 去重集合，若与请求显式传入的 `expected_missing_fields` 或 `expected_deferred_checks` 集合不一致，零副作用报 `MISSING_CONFIRMATION_STALE`；一致时按 `decision` 收口——`"确认完成"` 自底向上将全部活跃业务复合实例封板置为 `status = "已完成"`（保留各 `"暂缺"` 字段状态与说明不变，落实 `G4`）并将 `execution` 置为 `status = "已结束", outcome = "完成"`；`"放弃"` 保持含暂缺实例及祖先 `"处理中"` 不变并将 `execution` 置为 `status = "已结束", outcome = "未完成"`；
   - **`ok` 固定键序**：`["execution", "decision", "confirmed_missing_fields", "confirmed_deferred_checks", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]`。

#### （七）阶段 6 全部能力第 `0`–`3` 层检查优先级总表

1. **跨层与同层检查优先级规则**（每层全量通过后进入下一层，同层多错按左起参数顺序在首处错误返回且零副作用）：
   - **第 `0` 层**：顶层 `input` 非 JSON 对象 → `FORMAT_STRUCTURE_INVALID`；含 `"state"` 时按所属运行态级别（`unit.lookup` 走 `Level B`，其余 `6` 个新增能力走 `Level D`）装入校验（预置状态损坏抛 `CaseStateError`）。
   - **第 `1` 层**：空对象 `{}` 或直接属性值为 `null`、`{}`、未放行的 `[]`（仅 `run.confirm_missing_temp.expected_deferred_checks` 允许 `[]`）→ `FORMAT_STRUCTURE_INVALID`；含未知键 → `FORMAT_KEY_UNKNOWN`；缺必填键 → `FORMAT_KEY_MISSING`。
   - **第 `2` 层（左起参数词法与格式顺序）**：
     - `unit.lookup`：`instance_id (INSTANCE_ID_INVALID) → field (IDENTIFIER_INVALID) → params (PARAM_BINDING_INVALID) → model_instance / prompt_version (FORMAT_VALUE_INVALID) → fake_ai (FAKE_AI_SCRIPT_INVALID)`；
     - `unit.guide_question`：`execution_id (EXECUTION_ID_INVALID) → root_params (PARAM_BINDING_INVALID) → model_instance / prompt_version (FORMAT_VALUE_INVALID) → fake_ai (FAKE_AI_SCRIPT_INVALID)`；
     - `unit.impact_scope`：`instance_id (INSTANCE_ID_INVALID) → problem_id (PROBLEM_ID_INVALID) → asking_field (IDENTIFIER_INVALID) → answer_doc 词法 (MATERIAL_POSITION_INVALID) 与无起止整份文档检查 (FORMAT_VALUE_INVALID) → question_text (FORMAT_VALUE_INVALID) → model_instance / prompt_version (FORMAT_VALUE_INVALID) → fake_ai (FAKE_AI_SCRIPT_INVALID)`；
     - `run.answer_local` / `run.answer_with_impact`：`execution_id (EXECUTION_ID_INVALID) → problem_id (PROBLEM_ID_INVALID) → asking_field 词法 (IDENTIFIER_INVALID) 及无 problem_id 单传 asking_field (FORMAT_VALUE_INVALID) → question_text (FORMAT_VALUE_INVALID) → answer_text (MATERIAL_CONTENT_EMPTY) → model_instance / prompt_version (FORMAT_VALUE_INVALID) → fake_ai (FAKE_AI_SCRIPT_INVALID)`；
     - `run.mark_missing_temp`：`execution_id (EXECUTION_ID_INVALID) → problem_id (PROBLEM_ID_INVALID) → provided_by / provide_when 无双引号普通文本检查 (FORMAT_VALUE_INVALID) → model_instance / prompt_version (FORMAT_VALUE_INVALID) → fake_ai (FAKE_AI_SCRIPT_INVALID)`；
     - `run.confirm_missing_temp`：`execution_id (EXECUTION_ID_INVALID) → decision 枚举 (FORMAT_VALUE_INVALID) → expected_missing_fields 数组形态 (FORMAT_STRUCTURE_INVALID)、元素词法 (INSTANCE_POSITION_INVALID) 及字段级位置与去重检查 (FORMAT_VALUE_INVALID) → expected_deferred_checks 数组形态 (FORMAT_STRUCTURE_INVALID)、元素词法 (DEF_POSITION_INVALID) 及校验成员与去重检查 (FORMAT_VALUE_INVALID)`。
   - **第 `3` 层（存在性、状态门卫与调用期顺序）**：
     - `unit.lookup`：`INSTANCE_NOT_FOUND → INSTANCE_IMMUTABLE → R6 内置实例拦截 (FORMAT_VALUE_INVALID) → 参数语义核对 (PARAM_BINDING_INVALID) → FIELD_NOT_DECLARED → FIELD_KIND_MISMATCH → FIELD_NOT_PENDING → DEPENDENCY_NOT_READY → INSTANCE_MATERIAL_EMPTY → MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED → FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT`；
     - `unit.guide_question`：`EXECUTION_NOT_FOUND → EXECUTION_STATE_INVALID → ROOT_INSTANCE_NOT_FOUND → 根参数语义核对 (PARAM_BINDING_INVALID) → NO_GUIDANCE_PENDING → MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED → FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT`；
     - `unit.impact_scope`：`INSTANCE_NOT_FOUND → INSTANCE_IMMUTABLE → R6 内置实例拦截 (FORMAT_VALUE_INVALID) → PROBLEM_NOT_FOUND → PROBLEM_NOT_AWAITING_GUIDE → asking_field 未声明 (FIELD_NOT_DECLARED) / 非待引导关联字段 (FORMAT_VALUE_INVALID) → answer_doc 不存在 (MATERIAL_DOC_NOT_FOUND) / 非用户补充 (FORMAT_VALUE_INVALID) / 已被注解占用 (STORAGE_CONFLICT) → MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED → FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT`；
     - `run.answer_local` / `run.answer_with_impact`：`EXECUTION_NOT_FOUND → PLAN_NOT_FOUND → EXECUTION_STATE_INVALID → ROOT_INSTANCE_NOT_FOUND → 目标问题与字段解析（NO_GUIDANCE_PENDING / PROBLEM_NOT_FOUND / PROBLEM_NOT_AWAITING_GUIDE / FIELD_NOT_DECLARED / FORMAT_VALUE_INVALID） → MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED → FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT`；
     - `run.mark_missing_temp`：`EXECUTION_NOT_FOUND → PLAN_NOT_FOUND → EXECUTION_STATE_INVALID → ROOT_INSTANCE_NOT_FOUND → 目标问题解析（NO_GUIDANCE_PENDING / PROBLEM_NOT_FOUND / PROBLEM_NOT_AWAITING_GUIDE） → MODEL_INSTANCE_NOT_FOUND / MODEL_INSTANCE_DISABLED → provided_by / provide_when 列宽预检 (STORAGE_CONFLICT) → FAKE_AI_NO_MATCH / AI_INVOCATION_FAILED / AI_OUTPUT_INVALID / STORAGE_CONFLICT`；
     - `run.confirm_missing_temp`：`EXECUTION_NOT_FOUND → PLAN_NOT_FOUND → execution.status != "执行中" (EXECUTION_STATE_INVALID) → ROOT_INSTANCE_NOT_FOUND → 活跃树未收敛或无暂缺字段 (EXECUTION_STATE_INVALID) → MISSING_CONFIRMATION_STALE`。
2. **阶段 6 新增 `7` 个能力总表（合计 `137` 项 `(capability, error_code)` 映射）**：

| 能力名 | 步骤 / 用例组 / 运行态 | 输入（除可选 `"state"` 外） | `ok` 输出固定键序（`?` 为条件键） | 允许错误码集合 |
|---|---|---|---|---|
| `unit.lookup` | `6.1` / `TC-RUN-LOOKUP` / `Level B` | `{"instance_id": "r02", "field": 字段名, "params"?: {…}, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["instance", "resolution", "deferred_checks", "problems"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`INSTANCE_ID_INVALID`、`IDENTIFIER_INVALID`、`PARAM_BINDING_INVALID`、`FORMAT_VALUE_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`FIELD_NOT_DECLARED`、`FIELD_KIND_MISMATCH`、`FIELD_NOT_PENDING`、`DEPENDENCY_NOT_READY`、`INSTANCE_MATERIAL_EMPTY`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`21`） |
| `unit.guide_question` | `6.2` / `TC-RUN-GUIDE` / `Level D` | `{"execution_id": "r01", "root_params"?: {…}, "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["execution_id", "problem_id", "asking_instance_id", "asking_position", "asking_field", "fill_mode", "asked_questions", "question", "options"?]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`PARAM_BINDING_INVALID`、`FORMAT_VALUE_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`NO_GUIDANCE_PENDING`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`17`） |
| `run.answer_local` | `6.2` / `TC-RUN-GUIDE` / `Level D` | `{"execution_id": "r01", "problem_id"?: "p1", "asking_field"?: 字段名, "question_text": "…", "answer_text": "…", "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["execution", "annotation", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`PROBLEM_ID_INVALID`、`IDENTIFIER_INVALID`、`MATERIAL_CONTENT_EMPTY`、`FORMAT_VALUE_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`NO_GUIDANCE_PENDING`、`PROBLEM_NOT_FOUND`、`PROBLEM_NOT_AWAITING_GUIDE`、`FIELD_NOT_DECLARED`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`23`） |
| `run.mark_missing_temp` | `6.2` / `TC-RUN-GUIDE` / `Level D` | `{"execution_id": "r01", "problem_id"?: "p1", "provided_by": "…", "provide_when": "…", "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["execution", "problem", "missing_fields", "deferred_checks", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`PROBLEM_ID_INVALID`、`FORMAT_VALUE_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`NO_GUIDANCE_PENDING`、`PROBLEM_NOT_FOUND`、`PROBLEM_NOT_AWAITING_GUIDE`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`20`） |
| `unit.impact_scope` | `6.3` / `TC-RUN-IMPACT` / `Level D` | `{"instance_id": "r02", "problem_id": "p1", "asking_field"?: 字段名, "answer_doc": "src/d2", "question_text": "…", "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["annotation", "propagate", "regen_start_instance_id", "regen_start_position"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`INSTANCE_ID_INVALID`、`PROBLEM_ID_INVALID`、`IDENTIFIER_INVALID`、`MATERIAL_POSITION_INVALID`、`FORMAT_VALUE_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`INSTANCE_NOT_FOUND`、`INSTANCE_IMMUTABLE`、`PROBLEM_NOT_FOUND`、`PROBLEM_NOT_AWAITING_GUIDE`、`FIELD_NOT_DECLARED`、`MATERIAL_DOC_NOT_FOUND`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`21`） |
| `run.answer_with_impact` | `6.3` / `TC-RUN-IMPACT` / `Level D` | `{"execution_id": "r01", "problem_id"?: "p1", "asking_field"?: 字段名, "question_text": "…", "answer_text": "…", "model_instance"?: …, "prompt_version"?: …, "fake_ai": <脚本>}` | `["execution", "annotation", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`PROBLEM_ID_INVALID`、`IDENTIFIER_INVALID`、`MATERIAL_CONTENT_EMPTY`、`FORMAT_VALUE_INVALID`、`FAKE_AI_SCRIPT_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`NO_GUIDANCE_PENDING`、`PROBLEM_NOT_FOUND`、`PROBLEM_NOT_AWAITING_GUIDE`、`FIELD_NOT_DECLARED`、`MODEL_INSTANCE_NOT_FOUND`、`MODEL_INSTANCE_DISABLED`、`FAKE_AI_NO_MATCH`、`AI_INVOCATION_FAILED`、`AI_OUTPUT_INVALID`、`STORAGE_CONFLICT`（`23`） |
| `run.confirm_missing_temp` | `6.4` / `TC-RUN-END` / `Level D` | `{"execution_id": "r01", "decision": "确认完成"\|"放弃", "expected_missing_fields": […], "expected_deferred_checks": […]}` | `["execution", "decision", "confirmed_missing_fields", "confirmed_deferred_checks", "root_instance_id", "rendered_root", "instances", "problems", "unassigned", "annotations"]` | `FORMAT_STRUCTURE_INVALID`、`FORMAT_KEY_UNKNOWN`、`FORMAT_KEY_MISSING`、`EXECUTION_ID_INVALID`、`INSTANCE_POSITION_INVALID`、`DEF_POSITION_INVALID`、`FORMAT_VALUE_INVALID`、`EXECUTION_NOT_FOUND`、`PLAN_NOT_FOUND`、`EXECUTION_STATE_INVALID`、`ROOT_INSTANCE_NOT_FOUND`、`MISSING_CONFIRMATION_STALE`（`12`） |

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
| 0.5.5 存储与版本 | TC-DB、TC-VER（2.3 前拆为三组，编号对照见 `tc-ver-split.tsv`） | 2.2–2.5 |

## 七、核对工具

在仓库根目录运行：

```
python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types
```

最后一行应输出“全部通过”。加 `--reference` 时还会核对：交换格式样例中的每一个表达式、定义句、传参的值都能解析，并且往返不变；`TC-V-DRAFT`、`TC-V-FINAL`、`TC-V-CASCADE`、`TC-V-IO` 每个用例的前置状态本身合乎约定，执行后的类型库状态与返回结果一致（只读导出、导入预览、预演和未通过的用例状态不变）；阶段 3 链接与执行计划用例组（`TC-LINK-EXEC`、`TC-LINK`、`TC-PLAN`）每个用例的前置状态本身合乎约定（含 `finalized` 与 `corrupted_finalized` 的并集拓扑与单类型 `S` 组规则核对），执行后的统一状态快照（`library`、`allocated_ids`、`executions`）与返回结果一致（只读、报错与 `"linked": false` 的用例状态不变）；阶段 4 运行底座用例组（`TC-SRC`、`TC-INST`、`TC-EVAL`、`TC-PROB`、`TC-AI`、`TC-SRC-LOC`）各能力的前置状态本身合乎约定、参考实现输出与期望一致、`20` 个有状态能力执行后的统一状态快照通过 `verify_post_state` 机械推导比对一致（只读、恒拒绝与前置报错的用例前后状态不变，`ai.call` 与 `ai.call_sequence` 调用期命中缓存及失败留痕精确一致），且 `src.locate_quote` 全部正例的定位结果经 `src.read_doc` 读回的原文切片与输入 `quote` 逐字一致；阶段 5 最小抽取闭环八个用例组（`TC-RUN-EXEC`、`TC-RUN-VAL`、`TC-RUN-COMP`、`TC-RUN-LIST`、`TC-RUN-CHK`、`TC-RUN-REGEN`、`TC-RENDER`、`TC-RUN-RECON`）及阶段 6 异常修补与人工交互四个用例组（`TC-RUN-LOOKUP`、`TC-RUN-GUIDE`、`TC-RUN-IMPACT`、`TC-RUN-END`）每个用例的四级隔离前置状态本身合乎约定（含 `"已创建"` / `"已就绪"` 执行无归属实例、未归属记录或人工注解的跨表一致性核对），第 7 层与第 8 层全部 `20` 个能力的参考实现输出及固定键序与期望一致，且执行后的统一状态快照通过 `verify_post_state` 十一项强不变量机械比对一致（只读能力与前置/脚本报错零副作用，调用期 AI 缓存及跨执行重绑定、留痕、人工注解只增不删 `R7`、作废留痕与完结封板 `G1`–`G4`、暂缺依赖级联与未归属收敛精确一致）；并且将 `samples.json`（12 个类型）与 `goal.json`（6 个类型）依次导入定稿后，对全部 18 个 `@1` 已定稿类型逐一运行 `link.check`、`link.prepare_execution`（含 `baton-plan/1` 全层结构与键序核对、后状态核对）及 `link.get_plan` 读回比对，输出 `样例链接与执行计划：18 个已定稿类型全部核对`。改了用例之后，加 `--write` 重新生成 `coverage.md`。

类型库操作的随机回放（Java 逐条回放参考实现随机推演里全部九种类型库操作的成功调用，结果与操作后的库状态都要一致；回放文件固定种子，条数以文件为准）。生成与核对：

```
python3 docs/tests/tools/library_fuzz.py --scenarios 35 --export-ops server/src/test/resources/lang/library-ops-replay.jsonl
python3 docs/tests/tools/library_fuzz.py --check server/src/test/resources/lang/library-ops-replay.jsonl
python3 docs/tests/tools/library_fuzz.py --export-cascade-failed server/src/test/resources/lang/library-ops-replay-cascade-failed.jsonl
python3 docs/tests/tools/library_fuzz.py --check server/src/test/resources/lang/library-ops-replay-cascade-failed.jsonl
```

其中 `--export-cascade-failed` 从默认 3000 个场景中挑出结果含 `"检查不通过"` 的全部定稿与预演调用单独导出。`--check` 用参考实现重算文件中的每一条（结果与 `expect` 一致、后状态核对通过），最后一行应输出“回放核对：N 条，与参考实现全部一致”。改了参考实现或随机推演的生成器之后，用 `--export-ops` 与 `--export-cascade-failed` 重新生成两个回放文件；Java 侧由 `LibraryReplayTest` 将两个文件一并回放，随 `mvn test` 运行。

版本与级联的随机推演（固定随机种子，生成 3–8 个类型的小规模类型库跑 3000 个场景，独立提取依赖并逐步核对定稿与级联不变式 `a`–`f`、`g1`–`g5` 及 8 条关键路径覆盖）：

```
python3 docs/tests/tools/library_fuzz.py
```

输出为：

```
随机推演：种子 20261211，场景 3000 个，操作 101681 次，定稿与预演 12759 组（定稿通过 7350，未通过 5409）
路径覆盖：因写了非最新版本被V3拒绝 850（其中直接写旧版本 661，写成后下层又出新版本 189），已有草稿 1928，等待 761，检查不通过 287，本设计刚定稿而跳过 1500，已升级且causes不止一条 1299，草稿删除或设计放弃时该类型正处于落后 352，以落后类型的最新版本为底稿新建草稿 355
全部场景通过
```

导入导出的随机推演、往返核对（A1 原位替换往返、A2 真实样例 `samples.json` 与 `goal.json` 往返、A3 放弃后异名新建往返）及导入导出回放文件（已纳入 `LibraryReplayTest`，随 `mvn test` 一并回放）：

```
python3 docs/tests/tools/library_fuzz.py --io
python3 docs/tests/tools/library_fuzz.py --io --io-scenarios 35 --export-io-ops server/src/test/resources/lang/library-io-replay.jsonl
python3 docs/tests/tools/library_fuzz.py --check server/src/test/resources/lang/library-io-replay.jsonl
```

外部模型协作说明文字（`docs/design/types/ai-instructions.txt`）与规范及交换格式源文件的原文摘录逐字核对（规范或交换格式改版后把 `--check` 换成 `--write` 重新生成）：

```
python3 docs/design/types/tools/ai_instructions.py docs/meta-logic-v9.20.md docs/design/exchange-format.md --check docs/design/types/ai-instructions.txt
```

全仓库合法格式类型包存储往返预期清单核对（对照 `reference_db.py` 核对三份样例、`TC-MODEL` 读入成功包及四个静态检查用例组的设计包与 `finalized`）：

```
python3 docs/tests/tools/db_corpus_manifest.py server/src/test/resources/lang docs/design/types --check server/src/test/resources/lang/db-corpus-expected.tsv
```

最后一行应输出“预期清单核对通过”。改了 `TC-MODEL` 或四个静态检查用例组（`TC-S-STRUCT`、`TC-S-ARG`、`TC-S-EXPR`、`TC-X`）之后，把 `--check` 换成 `--write` 重新生成 `db-corpus-expected.tsv`。

真实临时 MySQL 库上的存储与版本核对测试（`@Tag("mysql")`，默认在常规 `mvn test` 中排除；2.2–2.5、2.7 共用；跑 `TC-DB`、`TC-V-DRAFT`、`TC-V-FINAL`、`TC-V-CASCADE`、`TC-V-IO`，走与 H2 相同的运行器路径，含类型库后状态核对）：先在本机 MySQL 上新建一个名称以 `baton_check_` 开头的临时库（护栏拒绝连接非 `baton_check_` 前缀的数据库，防止误操作正式库），通过 `-Dbaton.mysql.test.url`（或环境变量 `BATON_MYSQL_TEST_URL`，可选配 `baton.mysql.test.username`、`baton.mysql.test.password`）指定数据源运行，跑完后删除该临时库：

```
mysql -h 127.0.0.1 -P 3306 -u root -e "CREATE DATABASE baton_check_22 DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
mvn -f server/pom.xml test -Dgroups=mysql -Dsurefire.excludedGroups=ui-smoke -Dbaton.mysql.test.url="jdbc:mysql://127.0.0.1:3306/baton_check_22?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
mysql -h 127.0.0.1 -P 3306 -u root -e "DROP DATABASE baton_check_22;"
```
