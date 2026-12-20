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
| 设计阶段的核对工具：`casecheck.py`，参考实现 `reference_lex.py`、`reference_syntax.py`、`reference_model.py`、`reference_check.py`、`reference_db.py`、`reference_library.py`、`reference_link.py` | `docs/tests/tools/`（不是产品代码） |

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

能力的名字由“层.能力”组成。层与验证台的层级对应：`lex` 是第 1 层“词法”（计划 1.1），`syntax` 是第 2 层“句法”（计划 1.4、1.9），`model` 和 `check` 属于第 3 层“定义与检查”，分别是定义读写（计划 1.3）和静态检查（计划 1.5–1.8）；`db` 和 `library` 属于第 4 层“类型库”，分别是定义存取（计划 2.2）以及设计、版本与导入导出管理（计划 2.3–2.5、2.7）；`link` 属于第 5 层“链接”，包含单环节执行记录与全局标识、依赖树解析与链接校验、执行计划生成与快照读取（计划 3.1–3.3）。后续用例组新增的能力，在本节补充。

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

最后一行应输出“全部通过”。加 `--reference` 时还会核对：交换格式样例中的每一个表达式、定义句、传参的值都能解析，并且往返不变；`TC-V-DRAFT`、`TC-V-FINAL`、`TC-V-CASCADE`、`TC-V-IO` 每个用例的前置状态本身合乎约定，执行后的类型库状态与返回结果一致（只读导出、导入预览、预演和未通过的用例状态不变）；阶段 3 链接与执行计划用例组（`TC-LINK-EXEC`、`TC-LINK`、`TC-PLAN`）每个用例的前置状态本身合乎约定（含 `finalized` 与 `corrupted_finalized` 的并集拓扑与单类型 `S` 组规则核对），执行后的统一状态快照（`library`、`allocated_ids`、`executions`）与返回结果一致（只读、报错与 `"linked": false` 的用例状态不变）；并且将 `samples.json`（12 个类型）与 `goal.json`（6 个类型）依次导入定稿后，对全部 18 个 `@1` 已定稿类型逐一运行 `link.check`、`link.prepare_execution`（含 `baton-plan/1` 全层结构与键序核对、后状态核对）及 `link.get_plan` 读回比对，输出 `样例链接与执行计划：18 个已定稿类型全部核对`。改了用例之后，加 `--write` 重新生成 `coverage.md`。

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
python3 docs/design/types/tools/ai_instructions.py docs/meta-logic-v9.18.md docs/design/exchange-format.md --check docs/design/types/ai-instructions.txt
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
