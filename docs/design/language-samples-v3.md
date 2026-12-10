# 语言样例集（v3）

> 日期：2026-12-10
> 依据：《元逻辑 v9.3》
> v3 相对 v2：按 v9.3 把表达式中定义数据的子字段改用标识符（如 `{value_form.base}`）；写明构件样例和目标拆解分属两个设计；对规范章节的引用不再写版本号
> v2 相对 v1：按 v9.2 调整（参数数量、执行链写法、自然语言校验里的名字），并补充可选参数、单个字面量传参、带名字的自然语言校验等样例
> 对应计划：第 0.2 步；第 0.3 步修订
>
> 结构：一、说明 → 二、构件样例（12 个类型和一条执行链） → 三、试验样例：目标拆解（6 个类型） → 四、覆盖表 → 五、写样例时发现的规范问题及处理

---

## 一、说明

**目的**：检验元逻辑的正确性、完整性、一致性。
- **完整性**：语言的每个构件，都能在某个样例里写出来；真实的需要（以目标拆解为试验）都能表达。写不出来的地方，就是规范的缺口。
- **一致性**：多个构件组合在一起时，各条规则不互相冲突。
- **正确性**：每个样例都应当通过全部静态检查（第四部分），定义句能按规则渲染。

**写法约定**

| 约定 | 说明 |
|---|---|
| 标识符与名称 | 字段写成“名称（标识符）”；定义句的槽位、表达式、传参一律用标识符 |
| 类型名 | 构件样例（第二部分）属于一个设计，目标拆解（第三部分）属于另一个设计；同一设计内彼此引用时写不带版本的全名（规范二、5） |
| 参数 | 参数写成“`$标识符` 名称：数量，类型”（规范三、1） |
| 描述 | 值类型、动态类型、引用的字段都写了描述（S5）；静态复合类型的字段省略描述 |
| 定义数据的子字段 | 用附录 A 的标识符，如 `{value_form.base}`、`{target.min_value}` |

样例只为覆盖语言构件，概念本身不求严谨。

---

## 二、构件样例

### 1. 人 `def/sample/basic/person`

描述：一个人的基本信息。

定义句：`{name}[，{age}岁 | ，年龄不详][，身高{height}米 | ，身高不详][，生于{birthday} | ，生日不详]，是否会员：{is_member}[，账户余额{balance}元 | ，无账户][，昵称{nicknames} | ，没有昵称]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 姓名（name） | 必填 | `def/core/text` | 人的姓名 | — |
| 年龄（age） | 可选 | `def/core/number` | 周岁 | 字段校验：`不低于 0`；`不高于 150` |
| 身高（height） | 可选 | `def/core/number` | 口径：米 | 字段校验：`不低于 0.3`；`不高于 2.6` |
| 生日（birthday） | 可选 | `def/core/time_point` | 出生日期 | — |
| 是否会员（is_member） | 必填 | `def/core/boolean` | 是否为会员 | — |
| 账户余额（balance） | 可选 | `def/core/number` | 口径：元，允许透支 | 字段校验：`不低于 -1000` |
| 昵称（nicknames） | 列表（至少 0 项，最多 3 项） | `def/core/text` | 别人对他的称呼 | 字段校验（每项，自然语言）：不含敬称 |

类型校验（自然语言）：年龄和生日都填写时，两者一致。

### 2. 团队 `def/sample/list/team`

定义句：`{team_name}团队，成员有{members}，负责人是{leader}[，副手为{deputies} | ，没有副手][，标签：{tags} | ，无标签]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 团队名称（team_name） | 必填 | `def/core/text` | 团队的名字 | — |
| 成员（members） | 列表（至少 1 项） | `def/sample/basic/person` | — | 字段校验（整体，自然语言）：都是同一个团队的成员 |
| 负责人（leader） | 必填 | 引用 `{members}` | 团队负责人 | — |
| 副手（deputies） | 列表（至少 0 项） | 引用 `{members}` | 协助负责人的成员 | 字段校验（每项，表达式）：`{deputies} 不等于 {leader}` |
| 标签（tags） | 列表（至少 0 项，最多 5 项） | `def/core/text` | 团队的职能标签 | 字段校验（每项）：`属于 {"研发", "产品", "运营", "设计"}` |

类型校验（表达式）：`{leader} 属于 {members}`

### 3. 任务 `def/sample/param/task`

参数：
- `$candidates` 候选人：列表，`def/sample/basic/person`
- `$deadline` 截止时间：必填，`def/core/time_point`

定义句：`{title}，由{assignee}负责，计划于{planned_finish}完成[，{reminder}提醒 | ，不设提醒]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 标题（title） | 必填 | `def/core/text` | 任务做什么 | — |
| 执行人（assignee） | 必填 | 引用 `{$candidates}` | 负责这项任务的人 | — |
| 计划完成（planned_finish） | 必填 | `def/core/time_point` | 计划完成的日期 | 字段校验：`不高于 {$deadline}` |
| 提醒（reminder） | 可选 | `def/core/relative_time` | 相对于“开工”的提醒时间 | — |

### 4. 里程碑 `def/sample/param/milestone`

参数：
- `$people` 可用人员：列表，`def/sample/basic/person`
- `$deadline` 截止时间：必填，`def/core/time_point`
- `$budget_cap` 预算上限：可选，`def/core/number`

定义句：`里程碑{milestone_name}，于{due}到期[，成本{cost}万元 | ，成本未定]，包括任务{tasks}。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验与传参 |
|---|---|---|---|---|
| 名称（milestone_name） | 必填 | `def/core/text` | 里程碑的名字 | — |
| 到期日（due） | 必填 | `def/core/time_point` | 里程碑到期的日期 | 字段校验：`不高于 {$deadline}` |
| 成本（cost） | 可选 | `def/core/number` | 口径：万元 | 字段校验：`{$budget_cap} 为空 或 {cost} 不高于 {$budget_cap}` |
| 任务（tasks） | 列表（至少 1 项） | `def/sample/param/task` | — | 传参：`$candidates = {$people}`，`$deadline = {due}` |

类型校验（自然语言）：`{milestone_name}` 能概括 `{tasks}` 的共同目的

### 5. 项目 `def/sample/param/project`

参数：
- `$allowed_tags` 允许的标签：列表，`def/core/text`
- `$org` 所属组织：必填，`def/core/text`
- `$currency` 记账货币：必填，`def/core/text`

定义句：`{project_name}由{sponsor}发起，{team}负责，处于{phase}阶段，截止{deadline}[，预算{budget}万元 | ，预算未定][，重点关注{focus_tag} | ，无重点标签]，里程碑包括{milestones}。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验与传参 |
|---|---|---|---|---|
| 项目名称（project_name） | 必填 | `def/core/text` | 项目的名字 | — |
| 发起方（sponsor） | 必填 | `def/core/text` | 发起项目的组织 | 字段校验：`等于 {$org}` |
| 团队（team） | 必填 | `def/sample/list/team` | — | — |
| 截止时间（deadline） | 必填 | `def/core/time_point` | 项目截止日期 | 字段校验（自然语言）：是一个工作日 |
| 阶段（phase） | 必填 | `def/core/text` | 项目当前所处阶段 | 字段校验：`属于 {"立项", "执行", "收尾"}` |
| 预算（budget） | 可选 | `def/core/number` | 口径：万元 | 字段校验：`不低于 0`；（自然语言）金额以 `{$currency}` 计 |
| 重点标签（focus_tag） | 可选 | `def/core/text` | 本项目重点关注的职能 | 字段校验：`属于 {$allowed_tags}` |
| 里程碑（milestones） | 列表（至少 1 项） | `def/sample/param/milestone` | — | 传参：`$people = {team.members}`，`$deadline = {deadline}`，`$budget_cap = {budget}` |

类型校验（表达式）：
1. `{budget} 不为空 或 {phase} 等于 "立项"`：过了立项阶段，必须有预算
2. `非 ({phase} 等于 "收尾" 且 {focus_tag} 不为空)`：收尾阶段不再设重点标签

### 6. 项目集 `def/sample/param/portfolio`（第一个环节的入口）

定义句：`{owner_org}的项目集，包括{projects}。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验与传参 |
|---|---|---|---|---|
| 所属组织（owner_org） | 必填 | `def/core/text` | 项目集所属的组织 | — |
| 项目（projects） | 列表（至少 1 项） | `def/sample/param/project` | — | 传参：`$allowed_tags = {"研发", "产品", "运营"}`，`$org = {owner_org}`，`$currency = "人民币"` |

### 7. 日程 `def/sample/time/schedule`

定义句：`{event_name}，从{start_at}到{end_at}，全天：{all_day}[，须在{window}内 | ，不限时段][，{remind}提醒 | ，不提醒][，{follow_up}复盘 | ，不复盘]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 事件名称（event_name） | 必填 | `def/core/text` | 日程上的事件 | — |
| 开始（start_at） | 必填 | `def/core/time_point` | 开始时间 | — |
| 结束（end_at） | 必填 | `def/core/time_point` | 结束时间 | 字段校验：`不低于 {start_at}` |
| 全天（all_day） | 必填 | `def/core/boolean` | 是否全天事件 | — |
| 时段（window） | 可选 | `def/core/time_span` | 允许安排的时间范围 | — |
| 提醒（remind） | 可选 | `def/core/relative_time` | 相对于“开始”的提醒时间 | 字段校验（自然语言）：所指的事件与本日程有关 |
| 复盘（follow_up） | 可选 | `def/core/relative_time` | 相对于“开始”的复盘时间 | — |

类型校验（表达式）：
1. `{window} 为空 或 {start_at} 属于 {window}`
2. `{remind} 为空 或 {follow_up} 为空 或 {remind} 不高于 {follow_up}`
3. `{all_day} 等于 否 或 ({start_at} 等于 {end_at})`
4. `{start_at} 不低于 2026-01-01 且 {end_at} 属于 2026-01-01 ~ 2027-12-31`
5. `{remind} 为空 或 {remind} 不高于 "开始" 后 7 天`

### 8. 度量 `def/sample/dyn/metric`

描述：对某个观察对象的一次度量。

定义句：`{subject}以{value_form}衡量，当前为{current}，目标是{target}。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 观察对象（subject） | 必填 | `def/core/text` | 被度量的对象 | — |
| 取值形式（value_form） | 必填 | `def/core/value_type_def` | 观察对象取值的类型和范围；在定义数据的描述里写明口径 | 字段校验：`{value_form.base} 不等于 def/core/boolean` |
| 当前值（current） | 必填 | `{value_form}` | 观察对象现在的取值 | — |
| 目标（target） | 必填 | `def/core/value_type_def` | 希望达到的取值范围 | 字段校验：<br>1. `{target.base} 等于 {value_form.base}`<br>2. `{target.min_value} 为空 或 {target.min_value} 属于 {value_form}`<br>3. `{target.max_value} 为空 或 {target.max_value} 属于 {value_form}` |

类型校验（表达式）：`{current} 不属于 {target}`，即当前还没有达到目标。

### 9. 复核 `def/sample/dyn/review`

定义句：`复核{metric}，复核值为{recheck}，结果一致：{consistent}。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 度量（metric） | 必填 | `def/sample/dyn/metric` | — | — |
| 复核值（recheck） | 必填 | `{metric.value_form}` | 复核时重新测得的值 | — |
| 是否一致（consistent） | 必填 | `def/core/boolean` | 复核值与当前值是否一致 | — |

类型校验（表达式）：`{consistent} 等于 否 或 {recheck} 等于 {metric.current}`

### 10. 事件 `def/sample/dyn/event`

定义句：`{category}事件，见证人{witnesses}，详情按{detail_structure}记录：{detail}[，相关记录{related} | ，无相关记录]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验与传参 |
|---|---|---|---|---|
| 类别（category） | 必填 | `def/core/text` | 事件的类别 | — |
| 见证人（witnesses） | 列表（至少 1 项） | `def/sample/basic/person` | — | — |
| 详情的结构（detail_structure） | 必填 | `def/core/composite_type_def` | 这一类事件需要说清哪些要素 | — |
| 详情（detail） | 必填 | `{detail_structure}` | 按结构提取的事件详情 | 传参：`$people = {witnesses}` |
| 相关记录（related） | 列表（至少 0 项） | `{detail_structure}` | 同类的其他记录 | 传参：`$people = {witnesses}` |

两处使用都写了传参，所以 AI 生成的“详情的结构”必须声明参数 `$people`（列表，`def/sample/basic/person`），否则动态链接不通过（D2）。

### 11. 大纲 `def/sample/recursion/outline`

定义句：`{title}，按{section_structure}分为{sections}。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 标题（title） | 必填 | `def/core/text` | 大纲的标题 | — |
| 章节的结构（section_structure） | 必填 | `def/core/composite_type_def` | 本大纲的章节要说清哪些要素；章节可以再包含子大纲，类型为 `def/sample/recursion/outline` | — |
| 章节（sections） | 列表（至少 1 项） | `{section_structure}` | 各个章节 | — |

AI 如果在章节结构里用到“大纲”自身，就形成两种递归点：同一个静态类型再次出现，以及动态复合实例里又套动态复合实例（五、10）。

### 12. 评审 `def/sample/chain/appraisal`（第二个环节的入口）

参数：
- `$projects` 待评项目：列表，`def/sample/param/project`

定义句：`评审结论为{verdict}[，最佳项目是{best_project} | ，未评出最佳项目][，评语：{comments} | ，无评语]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 结论（verdict） | 必填 | `def/core/text` | 评审结论 | 字段校验：`属于 {"通过", "不通过", "待定"}` |
| 最佳项目（best_project） | 可选 | 引用 `{$projects}` | 评出的最佳项目 | — |
| 评语（comments） | 列表（至少 0 项） | `def/core/text` | 评审意见 | — |

### 13. 执行链

```
执行链 sample_chain
  环节 plan       入口 def/sample/param/portfolio
  环节 appraise   入口 def/sample/chain/appraisal    $projects = {plan.projects}
```

`{plan.projects}` 表示环节 plan 输出中的“项目”字段（规范五、2）。

---

## 三、试验样例：目标拆解

用目标拆解来检验语言能否表达真实的需要，不求严谨。

### 1. 目标 `def/goal/goal`（入口）

定义句：`{beneficiaries}在{scenario_effects}中获益[；须遵守{restrictions} | ；无限制][；可动用{resources} | ；无可用资源]。`

| 字段 | 数量 | 类型或引用 | 描述 | 传参 |
|---|---|---|---|---|
| 受益者（beneficiaries） | 列表（至少 1 项） | `def/core/text` | 作用落在其身上的具体角色，每项一个 | — |
| 场景作用（scenario_effects） | 列表（至少 1 项） | `def/goal/scenario_effect` | — | `$beneficiaries = {beneficiaries}` |
| 限制（restrictions） | 列表（至少 0 项） | `def/goal/restriction` | — | — |
| 资源（resources） | 列表（至少 0 项） | `def/goal/resource` | — | — |

### 2. 场景作用 `def/goal/scenario_effect`

参数：`$beneficiaries` 受益者：列表，`def/core/text`

定义句：`在{scene_structure}“{scene}”中，观察{observables}，产生{effects}。`

| 字段 | 数量 | 类型或引用 | 描述 | 传参 |
|---|---|---|---|---|
| 场景的结构（scene_structure） | 必填 | `def/core/composite_type_def` | 这一类场景需要说清哪些要素 | — |
| 场景（scene） | 必填 | `{scene_structure}` | 作用发生的情境 | — |
| 观察项（observables） | 列表（至少 1 项） | `def/core/text` | 在这个场景里要观察的对象 | — |
| 作用（effects） | 列表（至少 1 项） | `def/goal/effect` | — | `$beneficiaries = {$beneficiaries}`，`$observables = {observables}` |

### 3. 作用 `def/goal/effect`

参数：`$beneficiaries` 受益者：列表，`def/core/text`；`$observables` 观察项：列表，`def/core/text`

定义句：`让{affected}的{indicator}从{current}变为{expected}[，于{observe_at}观察 | ，不限观察时点][，方案建议：{suggestions} | ，暂无方案建议]。`

| 字段 | 数量 | 类型或引用 | 描述 | 校验与传参 |
|---|---|---|---|---|
| 受益者（affected） | 列表（至少 1 项） | 引用 `{$beneficiaries}` | 这个作用落在谁身上 | — |
| 指标（indicator） | 必填 | `def/goal/indicator` | — | 传参：`$observables = {$observables}` |
| 现状（current） | 必填 | `{indicator.value_form}` | 观察对象现在的取值，只写事实 | — |
| 期望（expected） | 必填 | `def/core/value_type_def` | 希望达到的取值范围 | 字段校验：<br>1. `{expected.base} 等于 {indicator.value_form.base}`<br>2. `{expected.min_value} 为空 或 {expected.min_value} 属于 {indicator.value_form}`<br>3. `{expected.max_value} 为空 或 {expected.max_value} 属于 {indicator.value_form}` |
| 观察时点（observe_at） | 可选 | `def/core/relative_time` | 作用要过一段时间才看得出时，写明何时观察 | — |
| 方案建议（suggestions） | 列表（至少 0 项） | `def/core/text` | 实现这个作用的做法，标定阶段可以为空 | — |

类型校验（表达式）：`{current} 不属于 {expected}`

### 4. 指标 `def/goal/indicator`

参数：`$observables` 观察项：列表，`def/core/text`

定义句：`{subject}（取值形式：{value_form}）`

| 字段 | 数量 | 类型或引用 | 描述 |
|---|---|---|---|
| 观察对象（subject） | 必填 | 引用 `{$observables}` | 这个指标观察的是哪一项 |
| 取值形式（value_form） | 必填 | `def/core/value_type_def` | 取值的类型和范围；在定义数据的描述里写明口径 |

### 5. 限制 `def/goal/restriction`

定义句：`{content}（{nature}）`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 内容（content） | 必填 | `def/core/text` | 达成过程中不能违反的条件 | 字段校验（自然语言）：能判断是否被违反 |
| 性质（nature） | 必填 | `def/core/text` | 这条限制能否商量 | 字段校验：`属于 {"不可商量", "可商量"}` |

### 6. 资源 `def/goal/resource`

定义句：`{content}（{status}[，来源：{source} | ，无需说明来源]）`

| 字段 | 数量 | 类型或引用 | 描述 | 校验 |
|---|---|---|---|---|
| 内容（content） | 必填 | `def/core/text` | 可以动用的东西 | — |
| 状态（status） | 必填 | `def/core/text` | 已经有了，还是要去获取 | 字段校验：`属于 {"已有", "还要获取"}` |
| 来源（source） | 可选 | `def/core/text` | 还要获取的，从哪里来 | — |

类型校验（表达式）：`{status} 等于 "已有" 或 {source} 不为空`

---

## 四、覆盖表

样例编号：人 1、团队 2、任务 3、里程碑 4、项目 5、项目集 6、日程 7、度量 8、复核 9、事件 10、大纲 11、评审 12、执行链 13；目标拆解记为 G。

### 1. 命名与字面量

| 构件 | 覆盖 |
|---|---|
| 多级命名空间 | 全部（如 `def/sample/param/task`） |
| 同一设计内不带版本的引用 | 全部 |
| 内置类型全名 | 全部 |
| 表达式中的文本字面量（加引号） | 5、7、G |
| 数值：整数、小数、负数 | 1（`150`、`0.3`、`-1000`） |
| 布尔 | 7、9 |
| 时点 | 7（`2026-01-01`） |
| 时间段 | 7（`2026-01-01 ~ 2027-12-31`） |
| 相对时间（事件名加引号） | 7（`"开始" 后 7 天`） |
| 集合 | 2、5、6、12、G |
| 类型字面量 | 8（`def/core/boolean`） |

### 2. 字段

| 构件 | 覆盖 |
|---|---|
| 必填 | 全部 |
| 可选 | 1、3、5、7、12、G |
| 列表，至少 0 项 | 1、2、10、12、G |
| 列表，至少 1 项 | 2、4、5、6、10、11、G |
| 列表，写了最多几项 | 1、2 |
| 取值方式：引用本类型的列表字段 | 2 |
| 取值方式：引用列表参数 | 3、12、G |
| 引用的列表（列表 + 引用） | 2、G |
| 内置类型：文本、数值、布尔、时点、时间段、相对时间 | 1、7、G |
| 静态复合类型 | 2、4、5、6、9、10、G |
| 同一个静态类型在多处使用 | 人：1 作为团队成员、3 和 4 作为参数类型、10 作为见证人 |
| 动态值类型（值类型扩展点） | 8、G |
| 动态复合类型（复合类型扩展点） | 10、11、G |
| 动态复合类型的列表 | 10、11 |
| 用路径看到的定义字段 | 9（`{metric.value_form}`）、G（`{indicator.value_form}`） |
| 描述：必须写 / 省略 | 全部 / 2、4、5、6、9、10、G |
| 类型的描述：有 / 没有 | 1、8 / 其余 |

### 3. 参数与传参

| 构件 | 覆盖 |
|---|---|
| 参数数量：必填 | 3、4、5 |
| 参数数量：可选 | 4（`$budget_cap`） |
| 参数数量：列表 | 3、4、5、12、G |
| 列表参数，用作引用目标（按引用传递） | 3、4、12、G |
| 列表参数，不作引用目标（按值传递） | 5（`$allowed_tags`） |
| 普通参数（按值传递） | 3、4、5 |
| 传参来源：集合字面量 | 6 |
| 传参来源：单个值的字面量 | 6（`"人民币"`） |
| 可选字段传给可选参数 | 5 → 4（`$budget_cap = {budget}`） |
| 传参来源：本类型的依据参数 | 4（`{$people}`）、G |
| 传参来源：排在前面的字段 | 4（`{due}`）、5、6 |
| 传参来源：带路径的子字段 | 5（`{team.members}`） |
| 按引用传递跨两层（S10） | 5 → 4 → 3；G |
| 入口类型没有依据参数 | 6、G |
| 入口类型的依据参数来自上一环节，写成 `{环节标识.路径}` | 12、13 |
| 动态复合类型的传参（D2），且有多个使用处 | 10 |

### 4. 定义句

| 构件 | 覆盖 |
|---|---|
| 普通槽位 | 全部 |
| 片段与为空时的写法 | 1、2、3、5、7、10、12、G |
| 列表的槽位 | 2、4、5、6、11、G |
| 引用的槽位 | 2、3、12、G |
| 复合类型的槽位 | 4、5、6、9、10、G |
| 定义字段的槽位 | 8、10、11、G |
| 动态类型的槽位 | 8、9、10、11、G |

### 5. 校验

| 构件 | 覆盖 |
|---|---|
| 字段校验：本身 × 简写 | 1、3、4、5、12、G |
| 字段校验：本身 × 表达式 | 8、G |
| 字段校验：本身 × 自然语言 | 5、7、G |
| 自然语言校验里写 `{名字}`（字段、参数） | 4、5 |
| 字段校验：每项 × 简写 | 2 |
| 字段校验：每项 × 表达式 | 2 |
| 字段校验：每项 × 自然语言 | 1 |
| 字段校验：整体 × 自然语言 | 2 |
| 一个字段有多条校验 | 1、8、G |
| 类型校验：表达式 | 2、5、7、8、9、G |
| 类型校验：自然语言 | 1、4 |
| 没有类型校验 | 3、6、10、11、12 |

### 6. 运算与表达式

| 构件 | 覆盖 |
|---|---|
| 属于集合 | 2、5、12、G |
| 属于列表：引用，比身份 | 2 |
| 属于列表：值，比相等 | 5（`{$allowed_tags}`） |
| 属于类型（动态类型） | 8、G |
| 属于时间段 | 7 |
| 不属于 | 8、G |
| 等于 / 不等于：文本 | 5、G |
| 等于 / 不等于：引用 | 2 |
| 等于：时点 | 7 |
| 等于 / 不等于：类型 | 8、G |
| 等于：动态类型的值 | 9 |
| 不低于 / 不高于：数值（含参数） | 1、4、5 |
| 不低于 / 不高于：时点（含参数） | 3、4、7 |
| 不低于 / 不高于：相对时间 | 7 |
| 为空 / 不为空（含子字段路径） | 5、7、8、G |
| 为空用于可选参数 | 4 |
| 且、或、非、括号 | 5、7、9 |
| 定义数据的路径 | 8、G |

### 7. 尚未覆盖，留给后续步骤

| 构件 | 留到哪里 |
|---|---|
| 有序值类型之间的比较（如“低 / 中 / 高”） | 运行时由 AI 定义出有序的可选值，在 5.0、7.0 的运行样例中覆盖 |
| 违反各条规则的写法 | 0.5 测试用例（违规样例） |
| 不同事件的相对时间比较 | 运行时出现，4.0 的求值用例 |

---

## 五、写样例时发现的规范问题及处理

写样例本身就是一次对规范的检验。v1 发现的 5 个问题，已全部在规范 v9.2 中解决：

| 编号 | 问题 | v9.2 的处理 |
|---|---|---|
| 1 | 参数没有“数量”，无法声明列表参数 | 参数增加数量（必填 / 可选 / 列表）；`def/core/param` 增加数量字段；S7、S12、D2、L3 增加数量相容的要求 |
| 2 | 类型字面量算不算“字面量”，前后不一致 | 集合里只放值的字面量，元素类型相同；类型字面量不算值的字面量，只能单独出现；要表达“几个类型之一”用“或” |
| 3 | 执行链中上游输出的写法没有定义 | 写成 `{环节标识}` 或 `{环节标识.路径}` |
| 4 | S10 没有考虑带路径的情况 | 允许上层看得到的列表字段带路径，但不能穿过列表 |
| 5 | 自然语言校验能不能提到字段或参数 | 可以写 `{名字}`：按 S11 检查，计入 S15；AI 只拿到写到的名字的值 |

v2 写样例时没有发现新的规范问题。

第 0.3 步定交换格式时，又发现 3 个问题，已在规范 v9.3 中解决：

| 编号 | 问题 | v9.3 的处理 |
|---|---|---|
| 6 | 附录 A 的字段只有名称，没有标识符；样例 8 和目标拆解的表达式只能写成 `{value_form.基础}`，不符合标识符规则 | 附录 A 补上标识符，定义句、表达式、类型位置改用标识符；样例改写为 `{value_form.base}` |
| 7 | 附录 A 只检查字段标识符的写法，没有检查参数标识符的写法 | 参数的标识符也加上同样的内置校验 |
| 8 | 引用目标是列表参数时怎么写，附录 A 没有说清 | 写成名字：列表参数写 `$参数标识符`，与表达式一致 |
