# 交换格式 `baton-types/2`

> 日期：2026-12-10
> 依据：《元逻辑》附录 A（版本见 AGENTS.md 第 5 节）
> 对应计划：第 0.3 步；第 0.5.2 步补充读入规则（第五、七节）；第 0.5.3 步放宽语言版本（第三节）；0.5.1、0.5.2 审查后补充文本的规则、条件键、全名不重复、读入原文的要求（第五、七节）；0.5.3 审查后写明版本号的写法、旧版本的包按当前规范检查（第三节）
>
> 结构：一、用途与范围 → 二、原则 → 三、文件外层 → 四、类型条目 → 五、写法细则 → 六、内置包 → 七、怎么判断文件合格 → 八、规范写法 → 九、不在本格式内的内容 → 十、本步的文件与自检

---

## 一、用途与范围

用 JSON 表示类型定义，用于导入导出，以及作为测试和验证台的样例文件。定义本身存在结构化的库表里（计划 决策 B），JSON 只是交换格式。

一个文件叫一个“包”，分两种：

| 包 | 内容 | 用途 |
|---|---|---|
| 设计包 | 一个设计内的全部草稿 | 导入导出；导入时进入一个设计，先预览后确认（计划 2.7） |
| 内置包 | `def/core/` 下的全部内置类型 | 语言自带的种子数据，随语言版本发布；不通过页面导入 |

## 二、原则

| # | 原则 | 内容 |
|---|---|---|
| 1 | 结构照搬附录 A | 一个类型条目就是一份“复合类型定义”（`def/core/composite_type_def`），键名就是附录 A 中各字段的标识符。静态类型把“可读名”换成全名 `identifier`（附录 A 说明第 1 条）。因此动态定义提升为静态类型时可以原样搬过去，JSON 的键、库表中的标识符、表达式里的写法用的是同一个名字 |
| 2 | 只放定义的内容 | 版本号、状态、定稿时间、变更说明、升级原因属于类型库的记录，不放进格式。导入一律进入一个设计，成为草稿 |
| 3 | 原文照存 | 类型名、定义句、表达式、传参的值，都按规范写法存原文字符串；导入时由解析器检查，类型名解析成外键存库 |
| 4 | 只有一种写法 | 没有值的键不写；字段校验的简写一律展开为完整表达式；字段、参数、校验、传参的数组保持定义顺序 |

## 三、文件外层

| 键 | 内容 |
|---|---|
| `format` | 固定为 `baton-types/2` |
| `language_version` | 写这个包时依据的规范版本，写成“主版本.次版本”，两个数都是不写前导零的非负整数，如 `9.5`。读入时接受主版本相同、不高于当前版本的包；模型与存储的单包往返写出时沿用包里的版本（规范升级不必改动已有的包），而从类型库导出一个设计时一律写当前规范版本（导入落库后的草稿也一律记为当前版本，见 `docs/design/import-export.md`）。读入的包一律按当前版本的规范检查 |
| `package` | `设计` 或 `内置` |
| `design` | 设计包必须写，内置包不写：`name` 设计名称；`description` 说明，可选 |
| `value_types` | 内置包必须写，设计包不写：基础值类型，见第六节 |
| `types` | 类型条目，至少一个。设计包中顺序不限，定稿时按依赖关系自下而上排序 |

## 四、类型条目

一个类型条目的键，按附录 A 的字段顺序排列：

| 对象 | 键（附录 A 的字段） |
|---|---|
| 类型 | `identifier` 全名、`name` 名称、`description` 描述、`params` 参数、`sentence` 定义句、`fields` 字段、`type_checks` 类型校验 |
| 字段 | `identifier` 标识符、`name` 名称、`quantity` 数量、`list_spec` 列表规格、`type` 类型、`ref_target` 引用目标、`arguments` 传参、`description` 描述、`field_checks` 字段校验 |
| 列表规格 | `min_items` 至少几项、`max_items` 最多几项 |
| 参数 | `identifier` 标识符、`name` 名称、`quantity` 数量、`type` 类型 |
| 传参 | `param` 参数标识符、`value` 值 |
| 校验 | `scope` 作用对象、`form` 写法、`content` 内容 |

例：样例 4“里程碑”。

```json
{
  "identifier": "def/sample/param/milestone",
  "name": "里程碑",
  "params": [
    { "identifier": "people", "name": "可用人员", "quantity": "列表", "type": "def/sample/basic/person" },
    { "identifier": "deadline", "name": "截止时间", "quantity": "必填", "type": "def/core/time_point" },
    { "identifier": "budget_cap", "name": "预算上限", "quantity": "可选", "type": "def/core/number" }
  ],
  "sentence": "里程碑{milestone_name}，于{due}到期[，成本{cost}万元 | ，成本未定]，包括任务{tasks}。",
  "fields": [
    { "identifier": "milestone_name", "name": "名称", "quantity": "必填", "type": "def/core/text",
      "description": "里程碑的名字" },
    { "identifier": "due", "name": "到期日", "quantity": "必填", "type": "def/core/time_point",
      "description": "里程碑到期的日期",
      "field_checks": [ { "scope": "本身", "form": "表达式", "content": "{due} 不高于 {$deadline}" } ] },
    { "identifier": "cost", "name": "成本", "quantity": "可选", "type": "def/core/number",
      "description": "口径：万元",
      "field_checks": [ { "scope": "本身", "form": "表达式", "content": "{$budget_cap} 为空 或 {cost} 不高于 {$budget_cap}" } ] },
    { "identifier": "tasks", "name": "任务", "quantity": "列表", "list_spec": { "min_items": 1 },
      "type": "def/sample/param/task",
      "arguments": [ { "param": "candidates", "value": "{$people}" }, { "param": "deadline", "value": "{due}" } ] }
  ],
  "type_checks": [ { "scope": "本身", "form": "自然语言", "content": "{milestone_name} 能概括 {tasks} 的共同目的" } ]
}
```

（为便于阅读，这里把短对象写在一行；文件中一律按第八节的规范写法。）

## 五、写法细则

| 项目 | 写法 |
|---|---|
| 没有值 | 可选的键没有值时不写；列表一项都没有时也不写。不写 `null`，不写 `[]` |
| 类型名 | 三种写法：内置类型 `def/core/text`；静态类型写全名，同一设计内的草稿不带版本（`def/sample/basic/person`），设计之外的类型带版本（`def/x/y@3`）；动态类型写 `{value_form}`、`{indicator.value_form}` |
| 数量 | `必填`、`可选`、`列表`。只有列表字段写 `list_spec`，并且必须写 `min_items`；参数没有 `list_spec` |
| 取值方式 | `type` 和 `ref_target` 恰好写一个 |
| 引用目标 | 写成名字：排在前面的列表字段写它的标识符（`members`），列表参数写 `$参数标识符`（`$projects`），与表达式中的写法一致 |
| 传参 | `param` 写参数的标识符，不带 `$`；`value` 按“值”的句法写原文：`{due}`、`{$people}`、`{team.members}`、`"人民币"`、`{"研发", "产品"}` |
| 字段校验 | 简写“运算 值”展开为完整表达式，用本字段的标识符指代自己：`不高于 {$deadline}` 写成 `{due} 不高于 {$deadline}`。非列表字段的作用对象为 `本身`；列表字段写 `每项` 或 `整体` |
| 类型校验 | 作用对象一律为 `本身` |
| 自然语言校验 | `content` 是校验的原文；提到字段或参数时写 `{名字}`，如 `金额以 {$currency} 计` |
| 描述、名称 | 纯文字，不含 Markdown 记号；按文本的规则（规范一、5）：至少一个非空白字符，不含英文双引号和控制字符。设计的名称、说明也一样 |
| 定义句、校验原文、传参的值 | 按语言的写法存原文，可以含英文双引号（规范附录 A 说明）；至少一个非空白字符，不含控制字符 |
| 参数的类型 | 只能是内置类型或静态类型，不能是动态类型 |
| 全名不重复 | 同一个包里，类型条目的全名不重复；内置包中，基础值类型和类型条目的全名合在一起也不重复 |
| 条件键 | 有几个键要不要写，取决于同一对象里的另一个键：`design`、`value_types` 取决于 `package`；`list_spec` 取决于 `quantity`；`type` 与 `ref_target` 恰好写一个 |
| 读入 | 不要求键的顺序、缩进和换行符（读入宽松），但必须是合法的 JSON，同一个对象里不能有重复的键；写出一律按第八节的规范写法（写出严格） |

## 六、内置包

| 部分 | 内容 |
|---|---|
| `value_types` | 7 个基础值类型：文本、时点、时间段、相对时间、数值、布尔、类型（`def/core/type_ref`）。只写 `identifier`、`name`、`description`（`description` 可选，同类型条目的描述）；是否有序、字面量怎么写，这些语义由引擎按全名实现，不做成数据 |
| `types` | 附录 A 的 7 个定义格式：`value_type_def`、`composite_type_def`、`field`、`list_spec`、`param`、`argument`、`check`，写法与设计包的类型条目相同 |

内置包中有三样设计包不允许的写法：
- 类型为 `def/core/type_ref` 的字段（S19 只对内置开放）；
- 用 `{base}` 这种指向 type_ref 字段的类型（S16 内置定义另外允许）；
- 写法为 `内置` 的校验，内容是检查的代码名，如 `base_is_value_type`（S18）。代码名及其含义见附录 A。

内置类型跟随语言版本，条目中没有版本号。

## 七、怎么判断文件合格

| 包 | 合格的条件 |
|---|---|
| 设计包 | 1. 外层和每个条目只有本格式规定的键，取值在规定范围内<br>2. 每个类型条目都满足附录 A 中复合类型定义及其组成部分的校验（可读名取全名的最后一段）<br>3. 每个类型条目都通过静态语义规则（S 组）、V3 与 V6；类型名都能解析：内置类型、本设计内的草稿（不带版本）、或本设计无草稿的外部类型的最新定稿版本（带版本） |
| 内置包 | 语言自带，随实现一起发布，不按附录 A 检查（它含有附录 A 不允许出现在定义数据里的“内置”写法）。由测试保证它与附录 A 一致 |

导入时，任何一处不合格，整个包在预览阶段被拒绝：格式层面的错误（以及导入目标设计状态、跨设计草稿冲突、外键引用、库表约束冲突）按检查顺序只报最先查到的第一处错误码；套用后的静态检查（S 组、V3、V6）不通过时，一次性列出全部问题（规则编号、定义位置），库状态不变。格式层面的错误码以及每个对象的四步检查顺序（结构，无条件键，决定条件键的取值与条件键，其余的值），见 `docs/tests/README.md` 第三节第 3 小节；导入导出的完整语义与检查顺序见 `docs/design/import-export.md`。

## 八、规范写法

导出时一律按下面的规范写法，这样“导出再导入，内容不变”可以逐字节比较：

- 键按第三、四节表中的顺序排列；
- 2 个空格缩进，每个键和数组元素各占一行；
- UTF-8 编码，中文不转义；
- 换行符为 LF，文件以一个换行结尾。

## 九、不在本格式内的内容

| 内容 | 原因与去处 |
|---|---|
| 版本号、状态、定稿时间、变更说明、升级原因、不再推荐 | 类型库的记录，存在库表里，不随定义交换 |
| 执行链 | 不是类型，入口又必须是已定稿的版本，而设计包里只有草稿；写法在计划 8.1 中定 |
| 运行时的动态定义 | 是内置类型 `composite_type_def` 等的实例，存在实例表里（计划第七节）；提升为静态类型后，才按本格式写成类型条目 |

## 十、本步的文件与自检

| 文件 | 内容 |
|---|---|
| `types/builtin.json` | 内置包：附录 A 的 7 个定义格式和 7 个基础值类型 |
| `types/samples.json` | 设计包“语言样例集·构件样例”：样例集第二部分的 12 个类型（执行链不在内） |
| `types/goal.json` | 设计包“语言样例集·目标拆解”：样例集第三部分的 6 个类型 |
| `types/tools/convert.py` | 从规范附录 A 和样例集 md 机械地生成以上三个文件，不手抄 |
| `types/tools/selfcheck.py` | 自检：格式、规范写法、可机械检查的静态规则、与 md 原文的数量一致 |
| `types/tools/mutate.py` | 检验自检本身：注入 38 种错误，确认每种都被查出 |

三个脚本是设计阶段的核对工具，不是产品代码；正式实现以规范为准。

自检覆盖的规则：格式（第七节第 1 条）、规范写法、S1、S3、S5、S6、S7（参数齐全、数量相容、类型一致）、S8、S9、S10、S11、S15、S16、S17、S18、S19、S20、设计内不带版本、类型名可解析，以及每个类型的字段、参数、传参、类型校验个数与 md 原文一致。

没有覆盖的：S12（运算两边的类型要求），需要表达式解析器，由 1.4、1.7 的正式实现检查；S13、S14（入口类型），要有执行链才能判断，留到 8.1。

运行方法（在仓库根目录）：

```
python3 docs/design/types/tools/convert.py docs/meta-logic-v9.18.md docs/design/language-samples-v3.md /tmp/out
diff -r /tmp/out docs/design/types --exclude=tools
python3 docs/design/types/tools/selfcheck.py docs/design/types/builtin.json docs/design/types/samples.json docs/design/types/goal.json --md docs/design/language-samples-v3.md
python3 docs/design/types/tools/mutate.py docs/design/types docs/design/language-samples-v3.md
```

规范的文件名随 AGENTS.md 第 5 节。第一、二行确认文件可以从规范和样例集原样重新生成；第三行应输出“全部通过”；第四行应输出“全部注入错误都被抓到”。
