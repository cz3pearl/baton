# 执行计划查看页面设计

> 日期：2026-12-18
> 依据：《元逻辑》（版本/文件见 `AGENTS.md` 第 5 节）一、1–3，五、1–3，五、7–8，五、10–11，五、15–16，七 V9；执行计划快照格式 `docs/tests/README.md` 第三节第 7 小节；用户拍板决定 `docs/process/decisions.md`（`DEC-20261218-01` 的 `Q1-A`、`Q2-A`，以及 `DEC-20261216-02`）；链接与执行计划接口设计 `docs/design/execution-plan-api.md`；类型库页面设计 `docs/design/type-library-pages.md`
> 对应计划：实施计划（版本/文件见 `AGENTS.md` 第 5 节）第四节第 3.4 步

---

## 一、页面定位、导航入口与五个用户目标（`G1`–`G5`）

### 1. 顶栏入口、双向互跳与验证台边界（`DEC-20261218-01` `Q1-A`）

1. **顶栏独立一级业务页签 `执行`**：
   - 在控制台顶栏 `.tab-nav` 中，于 `概念定义` 之后、`AI模型` 之前新增独立一级页签 **`执行`**（`button[data-tab="executions"]` → 面板 `#tab-executions`，地址 `#executions`，脚本 `web/executions.js`）。
   - 地址路由仅在页面初次加载时读取一次 `window.location.hash`：`#executions` 与 `#executions/<子路径>` 直接激活 `#tab-executions`（不注册 `hashchange` 监听，保持与未保存草稿离开保护解耦）；页内切换到 `执行` 页签时将地址写回 `#executions`。
   - 步骤 `3.4` 在此页签承载单环节链接校验与计划预览、带确认依据准备执行并保存计划、执行记录列表筛选、已保存 `baton-plan/1` 快照七项结构化查看及未结束执行作废；后续步骤 `5.9`（执行查看页）、`6.2`（引导与回答）、`8.1`（多环节执行链）直接在同一页签演进。
2. **与 `概念定义 -> 类型浏览` 已定稿静态类型详情双向互跳**：
   - 在 `概念定义 -> 类型浏览` 单类型详情顶栏（`B2` `#tl-detail-header`）对已定稿静态类型版本提供 **`预览执行计划`** 按钮（`#btn-tl-jump-exec-preview`），一键带入该 `<identifier>@<version>` 跳至 `执行` 页签并自动触发只读链接校验与计划预览；
   - 在 `执行` 页签的列表、执行详情、`L1`/`L2` 问题目标及 `baton-plan/1` 结构化计划中，所有已定稿静态类型版本（`def/…@版本`）与内置类型（`def/core/…`）均提供可点击跳转按钮，一键切回 `概念定义 -> 类型浏览` 打开对应精确版本或内置类型详情。
3. **验证台第 5 层保持通用展示**：
   - 验证台（`#tab-workbench`）第 5 层“链接”保持现有通用可折叠 JSON 结果树与格式化 JSON 视图，不在验证台中重复维护第二套执行计划结构化面板。

### 2. 用户目标清单（`G1`–`G5`）

| 目标编号 | 目标 | 核心回答与解决的问题 |
|---|---|---|
| **G1** | **校验链接并暴露阻塞问题** | 选定某个已定稿静态类型版本 `def/…@版本` 后，它的整棵 `V2` 依赖树能否通过 `L1`（每个依赖类型存在且已定稿）与 `L2`（同一类型在整棵树中只有一个版本）？若未通过，具体是哪条规则、在哪个定义位置出了什么问题、交给谁处理？ |
| **G2** | **逐项核对执行计划 7 项内容** | 链接通过推导出的（或历史执行保存的）`baton-plan/1` 执行计划中，依赖树包含哪些静态类型版本（`D1`）、有哪些动态类型槽位与使用处 `D2` 预解析传参、各类型依据参数按值还是按引用传递（`S10`）、字段按什么 `S4` 顺序处理及各自采用何种填写方式、每条校验由谁在何时按什么条件判定、哪些复合字段是可能递归点、同实例内有哪些重新生成依赖边？原始规范 JSON 全文长什么样？ |
| **G3** | **带确认依据准备执行并保存计划** | 如何在看清通过态预览计划后，输入环节标识 `stage` 并携带当前预览快照依据（`expected_preview`）原子创建执行记录（根实例标识即执行标识，状态 `"已就绪"`）并持久化计划快照？如何在输入改动未重预览或库状态并发变化时阻断盲目落库，并在成功后于视野内给出明确反馈？ |
| **G4** | **浏览执行记录并追溯不可变快照（`V9`）** | 库里有哪些执行记录（执行标识/根实例标识、环节标识、入口类型版本、状态、结局、取代关系、是否有计划快照、时间戳）？如何按状态与关键词筛选？事后类型库发生标为不再推荐、定稿升版级联或该执行被作废后，如何从 `run_plan.plan_json` 原样查看当时固化的执行计划快照并一键跳回对应静态类型版本详情？ |
| **G5** | **安全作废未结束执行并验证 `V9`** | 如何在看清未结束执行的当前最新状态（携带确认依据 `expected_current` 防并发状态改变）并可选记录取代执行标识 `superseded_by` 的前提下安全作废执行，且在作废后闭环确认全局标识不复用（`G3`）、原已保存执行计划快照完整保留可读（`V9`）？ |

---

## 二、视图结构、具名区块划分与接口字段映射（`B1`–`B7`）

`#tab-executions` 面板下设两个互斥视图：**主视图**（`#exec-main-view`，上方为链接预览与准备执行面板 `#exec-preview-panel`，下方为执行记录列表面板 `#exec-list-panel`）与**单条执行及计划快照详情视图**（`#exec-detail-panel`），配套页面底部作废执行确认弹窗 `#exec-void-modal`，共划分 7 个具名区块（`B1`–`B7`）。页面展示的每一项数据均严格来自下表列出的接口与字段，前端不做猜测性重算。

| 区块 | DOM 标识 | 服务目标 | 展示内容（正常态 / 空态 / 错误态）与交互动作 | 数据来源（HTTP 接口 → 返回字段） |
|---|---|---|---|---|
| **B1 入口类型选择与只读链接/计划预览栏** | `#exec-preview-panel` 顶栏<br>（含 `#exec-entry-select`、`#exec-entry-input`、`#btn-exec-preview`、`#btn-exec-clear-preview`、`#exec-preview-api-error`） | **G1、G2** | 1. **候选下拉 `#exec-entry-select`**：汇总库中全部已定稿静态类型的各个历史定稿版本（按 `identifier` 升序、版本号降序排列，注明中文名称及 `（最新）` 或 `（不再推荐）`）；当库中尚无任何已定稿静态类型时，仅显示空态占位项并将下拉框置为 `disabled`。<br>2. **入口版本输入框 `#exec-entry-input`**：选择下拉项时自动填入 `<identifier>@<version>`；同时支持手工输入任意字符串（用于测试不存在版本的 `L1` 或非法写法的 `400` 拦截）。输入非空白时启用 `#btn-exec-preview`（`预览执行计划`），为空白时置为 `disabled`。<br>3. **清空/收起按钮 `#btn-exec-clear-preview`**：仅在存在已展示的预览结果或接口报错时显示，点击清空当前预览状态。<br>4. **接口错误态 `#exec-preview-api-error`**：当请求因词法不合法、内置类型或不带版本号返回 `400` 时，原样展示服务端 `{error, message}` 并隐藏下方预览结果区。 | 1. 候选类型与版本清单：<br>• `GET /api/type-library/types` → `types[*].identifier`、`name`、`category`、`latest_version`、`deprecated`<br>• 存在多版本类型时结合 `GET /api/type-library/versions?identifier=…` → `versions[*].version`、`name`、`deprecated`<br>2. 执行只读预览：<br>• `POST /api/executions/preview`（请求 `{"entry_type": "def/…@版本"}`；报错读取 `{error, message}`） |
| **B2 链接校验结果与准备执行确认栏** | `#exec-preview-result-box`<br>（含 `#exec-link-banner`、`#exec-link-problems-wrap`、`#exec-link-problems-tbody`、`#exec-prepare-bar`、`#exec-stage-input`、`#exec-preview-stale-hint`、`#btn-exec-prepare`、`#exec-prepare-error`） | **G1、G3** | `POST /api/executions/preview` 返回 `HTTP 200` 后显示：<br>1. **链接未通过态（`linked === false`）**：`#exec-link-banner`（错误警示样式）显示 **`链接校验未通过（结局：执行未开始，共 N 处问题）`**；展开 `#exec-link-problems-wrap` 表格逐行列出全部 `L1` / `L2` 问题（列：规则 `rule`、问题种类 `kind`、定义位置 `at`、问题详情［`L1` 显示不可用目标 `target`；`L2` 显示冲突类型 `conflict_type` 及冲突版本集合 `versions`］、交出方向 `hand_to`、结局 `outcome`；其中库中存在的静态类型版本提供跳转按钮）；隐藏计划视图与准备栏，`#btn-exec-prepare` 保持 `disabled`。<br>2. **链接通过态（`linked === true`）**：`#exec-link-banner`（通过样式）显示 **`链接校验通过（入口 <entry_type>，依赖树共 M 个已定稿静态类型）`**；展开 `#exec-prepare-bar`（环节标识输入框 `#exec-stage-input` + **`生成并保存执行计划`** 按钮 `#btn-exec-prepare`）及下方同源渲染的 B5 + B6 预览计划。<br>3. **确认依据防盲交与防覆盖联动**：当且仅当存在通过态预览、`#exec-entry-input` 当前值与预览 `entry_type` 逐字一致且 `#exec-stage-input` 非空时，`#btn-exec-prepare` 启用；若预览后用户改动了 `#exec-entry-input`，立即显示 `#exec-preview-stale-hint`（**`入口类型已改动，请重新点击“预览执行计划”后再保存`**）并将 `#btn-exec-prepare` 置为 `disabled`。提交必带 `expected_preview: {entry_type, plan_json}`；若报 `409 PLAN_PREVIEW_STALE`，在 `#exec-prepare-error` 显示 **`预览结果已过期，请重新点击“预览执行计划”刷新后再保存`** 并将 `#btn-exec-prepare` 置为 `disabled`；其余报错原样显示 `{error, message}`。保存成功后自动打开该新执行的 B4–B6 详情视图，在 `#exec-detail-toast` 显示完成提示并自动滚入视野。 | 1. `POST /api/executions/preview`：<br>• 未通过：`linked`（`false`）、`outcome`、`problems[*].rule`、`kind`、`at`、`target`（`L1`）、`conflict_type` & `versions[*]`（`L2`）、`hand_to`、`outcome`<br>• 通过：`linked`（`true`）、`entry_type`、`dependencies[*]`、`plan`、`plan_json`<br>2. `POST /api/executions/prepare`（携带 `stage`、`entry_type`、`expected_preview`）：<br>• `linked`、`execution.execution_id`、`execution.stage`、`execution.entry_type`、`plan`、`plan_json`（失败读取 `{error, message}`） |
| **B3 执行记录列表与筛选栏** | `#exec-list-panel`<br>（含 `#exec-main-toast`、`#exec-list-count`、`#exec-filter-status`、`#exec-filter-keyword`、`#btn-exec-filter-reset`、`#btn-exec-refresh-list`、`#exec-list-table`、`#exec-list-tbody`） | **G4、G5** | 1. **筛选与工具栏**：`#exec-filter-status` 按 `全部状态` / `已就绪` / `执行中` / `已结束` / `已创建` 请求服务端筛选；`#exec-filter-keyword` 按执行标识 `execution_id`、环节标识 `stage`、入口类型 `entry_type` 或中文名 `entry_type_name` 做前端大小写不敏感子串过滤；无任何筛选条件时 `#btn-exec-filter-reset` 置为 `disabled`，有筛选条件时启用；`#btn-exec-refresh-list` 重新拉取执行列表与候选类型；`#exec-list-count` 显示当前匹配数 / 当前状态总数；面板顶栏下方设 `#exec-main-toast`（`.tl-toast-ok`）展示主列表作废完成提示。<br>2. **列表表格与空态**：按服务端 `id DESC` 顺序展示各列：执行标识（`execution_id`，附注 `根实例: <root_instance_id>`）、环节标识 `stage`、入口类型版本（`entry_type` + `entry_type_name`，附跳往类型详情按钮）、运行状态 `status` 徽章、执行结局 `outcome`（未结束显示 `-`；已作废且带 `superseded_by` 时附 `取代: <superseded_by>`）、计划快照（`has_plan` 为 `true` 显示 `已保存`，`false` 显示 `无计划`）、创建时间 `created_at`、结束时间 `ended_at`（未结束显示 `-`）、操作列（`查看计划`［`has_plan === false` 时显示 `查看记录`］按钮进入 B4 详情；当 `status !== "已结束"` 时另显示带 `data-danger="true"` 的 **`作废执行`** 按钮打开 B7 弹窗；行本身亦带 `data-clickable="true"` 点击非按钮区进入详情）。空库或无匹配记录时在 `#exec-list-tbody` 显示明确空态：**`当前没有匹配的执行记录；可在上方选择已定稿静态类型预览并生成执行计划。`**。 | `GET /api/executions[?status=…]`：<br>• `executions[*].execution_id`<br>• `executions[*].root_instance_id`<br>• `executions[*].stage`<br>• `executions[*].entry_type`<br>• `executions[*].entry_type_name`<br>• `executions[*].status`<br>• `executions[*].outcome`<br>• `executions[*].superseded_by`<br>• `executions[*].has_plan`<br>• `executions[*].created_at`<br>• `executions[*].updated_at`<br>• `executions[*].ended_at` |
| **B4 单条执行详情顶栏与元数据卡片** | `#exec-detail-panel` 顶部<br>（含 `#exec-detail-header`、`#btn-exec-back`、`#exec-detail-title`、`#exec-detail-badges`、`#btn-exec-repreview-entry`、`#btn-exec-detail-void`、`#exec-detail-toast`、`#exec-detail-meta-grid`、`#exec-detail-no-plan-note`） | **G4、G5** | 1. **详情顶栏**：`← 返回执行列表`（`#btn-exec-back`）切回 `#exec-main-view`；展示执行标识 `execution_id`、`status` 状态徽章、已结束时的 `outcome` 结局徽章；右侧操作区提供 **`以此入口重新预览`**（`#btn-exec-repreview-entry`，返回主视图并对该 `entry_type` 按当前最新类型库状态发起预览）以及仅当 `status !== "已结束"` 时显示的带 `data-danger="true"` 的 **`作废执行`**（`#btn-exec-detail-void`）；顶栏下方设 `#exec-detail-toast`（`.tl-toast-ok`）。<br>2. **元数据卡片 `#exec-detail-meta-grid`**：逐项展示执行标识 `execution_id`、根实例标识 `root_instance_id`（附规范根实例位置 `inst/<stage>[<root_instance_id>]`）、环节标识 `stage`、入口类型版本 `entry_type`（含 `entry_type_name` 与跳回类型版本详情按钮）、运行状态 `status`、执行结局 `outcome`（无则 `-`）、被取代执行 `superseded_by`（存在时渲染为可点击按钮一键切换到该取代执行详情，无则 `-`）、创建时间 `created_at`、更新时间 `updated_at`、结束时间 `ended_at`（无则 `-`）（以上时间戳均仅将 `T` 替换为空格原样展示，不做 `Date` 时区换算）；有计划快照时一并展示快照格式 `format_version`、快照保存时间 `plan_created_at`，并固定显示来源说明：**`快照来源：原样读取自 run_plan.plan_json（V9 固化保留，不随当前类型库重算）`**。<br>3. **无计划空态 `#exec-detail-no-plan-note`**：当 `execution.has_plan === false` 时显示 **`该执行处于“<status>”状态，未保存执行计划快照。`**，并隐藏下方 B5 与 B6。 | 1. `GET /api/executions/detail?execution_id=…`：<br>• `execution.*`（全部元数据与 `has_plan`）<br>2. 当 `execution.has_plan === true` 时读取 `GET /api/executions/plan?execution_id=…`：<br>• `execution.*`<br>• `format_version`<br>• `plan_created_at`<br>• `plan`<br>• `plan_json` |
| **B5 `baton-plan/1` 执行计划七项结构化视图** | 预览通过态挂载于 `#exec-preview-plan-box`；<br>已保存快照态挂载于 `#exec-detail-plan-box`<br>（内部含 `.exec-plan-summary-bar`、`.exec-plan-static-types`、`.exec-plan-dynamic-slots`、`.exec-plan-type-cards`） | **G2、G4** | **预览通过态与已保存快照态同源调用同一个纯渲染函数**，严格按规范 `五、3` 展示全部 7 项内容（全部 12 类对象、10 个条件子键及全部空数组空态见第三节）：<br>1. 计划总览栏（`format`、`entry_type`、静态类型数、动态槽位数、类型计划数）；<br>2. **第 ① 项 · 依赖树已定稿静态类型清单**（`static_types[*]`，`D1` 边界）；<br>3. **第 ② 项 · 动态类型定义槽位与 `D2` 预解析传参**（`dynamic_slots[*]`、`usages[*]`、`usages[*].arguments[*]`）；<br>4. 按类型展开的执行安排卡片（`type_plans[*]`，默认全部展开 `<details open>`）：<br>   • **第 ③ 项 · 依据参数传递方式**（`params[*].passing_mode`）；<br>   • **第 ④ 项 · `S4` 字段处理顺序、类别与填写方式**（`field_order[*]` + `fields[*]`）；<br>   • **第 ⑤ 项 · 校验判定人与判定时机**（`checks[*]` + `when`）；<br>   • **第 ⑥ 项 · 可能的递归点**（`recursion_points[*]`）；<br>   • **第 ⑦ 项 · 重新生成依赖关系**（`dependencies[*]`）。 | • 预览通过态：`POST /api/executions/preview` → `plan`<br>• 已保存快照详情态：`GET /api/executions/plan?execution_id=…` → `plan`（从 `run_plan.plan_json` 原样反序列化） |
| **B6 执行计划原始规范 JSON 查看区** | 预览态 `#exec-preview-raw-json-details`（含 `<pre id="exec-preview-raw-json-pre">`）；<br>快照态 `#exec-detail-raw-json-details`（含 `<pre id="exec-detail-raw-json-pre">`） | **G2、G4** | 位于 B5 下方的可折叠 `<details>` 区块（标题 **`查看原始规范 JSON（baton-plan/1）`**），`<pre>` 内通过 `textContent` **逐字原样输出**服务端返回的 2 空格缩进规范 JSON 文本 `plan_json`（预览态为 `CanonicalJsonPrinter` 输出，快照详情态为数据库 `run_plan.plan_json` 列原文，前端绝不二次解析重排）。 | • 预览通过态：`POST /api/executions/preview` → `plan_json`<br>• 已保存快照详情态：`GET /api/executions/plan?execution_id=…` → `plan_json` |
| **B7 作废执行确认弹窗** | `#exec-void-modal`<br>（含 `.tl-modal-sticky-shell`、独立滚动容器 `#exec-void-modal-body`、错误提示 `#exec-void-error`、当前状态依据卡片 `#exec-void-current-card`、可选取代执行输入 `#exec-void-superseded-by`、带 `data-danger="true"` 的确认按钮 `#btn-exec-confirm-void`） | **G5** | 1. 点击 B3 行内或 B4 顶栏的 `作废执行` 时，先实时请求 `GET /api/executions/detail?execution_id=…` 拉取目标执行当前最新状态；若已变为 `"已结束"` 则直接刷新页面并提示无需重复作废，否则打开 `#exec-void-modal`（固定底栏、滚动复位至顶部、自动聚焦并闭环接管 `Tab`/`Shift+Tab` 焦点循环，详见第四节第 4 小节）。<br>2. `#exec-void-current-card` 展示即将作废的目标 `execution_id` 及当时读取到的确认依据（环节标识 `stage`、入口类型 `entry_type`、当前状态 `status`），固定说明：**`作废后状态变为“已结束（已作废）”，全局标识不复用（G3），已保存的执行计划快照仍原样保留（V9）。`**；下方提供可选输入框 `#exec-void-superseded-by`（配库中其他执行标识 `<datalist>` 辅助输入，留空不传 `superseded_by`）。<br>3. 点击 `#btn-exec-confirm-void` 请求 `POST /api/executions/void`，**必带打开弹窗时读取的 `expected_current: {stage, entry_type, status}`**；报错（如 `409 EXECUTION_STATE_CHANGED`、`404 EXECUTION_NOT_FOUND`、`400 FORMAT_VALUE_INVALID`）在 `#exec-void-error` 原样显示；成功后关闭弹窗、刷新当前视图并在对应 `.tl-toast-ok` 视野内显示完成提示条。 | 1. 打开前读取最新依据：`GET /api/executions/detail?execution_id=…` → `execution.execution_id`、`stage`、`entry_type`、`status`<br>2. 确认作废：`POST /api/executions/void`（携带 `execution_id`、`expected_current`、可选 `superseded_by`）→ `execution.*` |

---

## 三、`baton-plan/1` 规范 `五、3` 全部 7 项内容同源结构化渲染规范

预览通过态（`#exec-preview-plan-box`）与已保存快照详情态（`#exec-detail-plan-box`）同源共用纯函数 `buildExecutionPlanViewHtml(plan, planJson, scopeId)`，对 `docs/tests/README.md` 第三节第 7 小节第（六）部分定义的 `baton-plan/1` **全部 12 类对象**、**全部 10 个条件子键**以及**全部空数组（`[]`）空态**作无遗漏结构化呈现：

### 1. 计划总览栏与第 ①、② 项跨类型全局区块

1. **顶层 `plan` 总览栏（`.exec-plan-summary-bar`）**：
   - 展示格式版本徽章 `plan.format`（`baton-plan/1`）、入口类型 `plan.entry_type`（可点击跳往类型版本详情），以及三项统计计数：依赖树静态类型 `plan.static_types.length` 个、动态类型定义槽位 `plan.dynamic_slots.length` 个、按类型执行安排 `plan.type_plans.length` 份。
2. **第 ① 项：依赖树已定稿静态类型清单（`D1` 边界，`plan.static_types[*]`，`.exec-plan-static-types`）**：
   - 表格逐行渲染 `static_types[*]` 的全部 5 个字段：序号、带版本类型名 `type`（渲染为 `button[data-exec-jump-type="<type>"]` 可点击跳往该版本详情；当 `type === plan.entry_type` 时附加 **`入口类型`** 徽章）、不带版本全名 `identifier`、锁定版本号 `@<version>`、中文名称 `name`、不再推荐标记 `deprecated`（`true` 显示警示徽章 **`不再推荐`**，`false` 显示 **`正常`**）。
3. **第 ② 项：动态类型定义槽位与 `D2` 预解析传参（`plan.dynamic_slots[*]`，`.exec-plan-dynamic-slots`）**：
   - **空态（`dynamic_slots.length === 0`）**：显式展示空态说明 **`本依赖树无动态类型定义槽位（dynamic_slots: []）`**；
   - **非空态**：按计划原序为每个槽位渲染一张槽位卡片：
     - **槽位头部**（`dynamic_slots[*]` 5 个字段）：定义位置 `defined_at`、所属类型 `owner_type`（可点击跳详情）、定义字段 `#<field>`、定义类别徽章 `definition_kind`（`值类型定义` / `复合类型定义`）、使用处计数（`共 N 处使用`）；
     - **使用处列表**（`dynamic_slots[*].usages[*]` 7 个字段）：
       - **空态（`usages.length === 0`）**：显式展示 **`无静态字段直接使用该动态类型槽位（usages: []）`**；
       - **非空态**：表格列出每处使用：使用位置 `used_at`、所属类型 `owner_type`（可点击跳详情）、使用字段 `#<field>`、数量 `quantity`、来源路径 `source_path`（拼接显示为 `{seg1.seg2…}`）、是否经由引用 `via_reference`（`true` 显示 **`经由引用`**，`false` 显示 **`直接路径`**）、`D2` 预解析传参清单 `usages[*].arguments[*]`：
         - `arguments.length === 0` 时显示 **`无传参（[]）`**；
         - 非空时逐条展示 `arguments[*]` 全部 4 个字段：`<param> = <value>` → 传入值类型 `value_type`（内置或已定稿静态类型渲染为可点击跳转按钮）与传入值数量 `value_quantity`。

### 2. 第 ③–⑦ 项按静态类型展开的执行安排卡片（`plan.type_plans[*]`）

按 `type_plans[*]` 顺序（与 `static_types[*]` 一一对应）为每个静态类型渲染一张默认展开的 `<details open class="exec-type-plan-card" data-type-plan="<tp.type>">`。卡片 `<summary>` 展示 `tp.type`（附跳转详情按钮）、中文名称 `tp.name`、版本号 `@<tp.version>` 及五类成员计数摘要（参数数、字段数、校验数、可能递归点数、重新生成依赖边数）；卡片正文固定包含以下 5 个具名子区块：

| 子区块 | 对应规范 `五、3` 条目与 `baton-plan/1` 路径 | 空数组（`[]`）空态文案 | 非空态展示字段与条件子键（`#1`–`#10`）呈现规则 |
|---|---|---|---|
| **(a) 第 ③ 项：依据参数与传递方式** | `S10`<br>`type_plans[*].params[*]` | `无依据参数（params: []）` | 表格展示全部 4 个字段：序号、参数标识符 `$<identifier>`、数量 `quantity`、参数类型 `type`（内置或静态类型可点击跳详情）、传递方式 `passing_mode`（`按引用` 与 `按值` 以区分色彩徽章呈现）。 |
| **(b) 第 ④ 项：`S4` 字段处理顺序、类别与填写方式** | `S4`、`五、4`、`五、8`、`DEC-20261216-02`<br>`type_plans[*].field_order[*]` + `fields[*]` | （每个复合类型至少 1 个字段；`field_order` 恒非空） | 1. 顶部顺序链显式渲染 `S4 字段处理顺序（field_order）`：`1. <id1> → 2. <id2> → …`。<br>2. 字段表展示 `fields[*]` 全部字段：`S4` 序号、字段 `identifier`、数量 `quantity`、处理类别 `category`（`值或引用` / `定义` / `复合`）、值种类 `value_kind`（7 种取值之一）、目标 `target`（内置与静态类型可点击跳详情，引用目标与动态路径以等宽代码显示）、**条件子键 `#1` `dynamic_source`**（存在时展示来源定义位置 `def/…@版本#字段`，省略时显示 `-`）、**条件子键 `#2` `fill_mode`**（`category === "值或引用"` 存在时展示 **`选择`** / **`抽取`** / **`运行时确定`** 徽章；`定义` 与 `复合` 省略时显示 `-`）。 |
| **(c) 第 ⑤ 项：校验判定人与判定时机** | 原则 5、`五、4`、`五、7`、`DEC-20261216-02`<br>`type_plans[*].checks[*]` + `checks[*].when` | `无字段校验与类型校验（checks: []）` | 表格按计划顺序（先按 `S4` 字段序排字段校验，再排类型校验）展示：定义位置 `at`、校验类别 `kind`（`字段校验` / `类型校验`）、**条件子键 `#3` `field`**（字段校验显示 `#<field>`，类型校验省略显示 `-`）、作用对象 `scope`（`本身` / `每项` / `整体`）、写法 `form`（`表达式` / `自然语言`）、判定人 `judge`（**`系统`** / **`AI`** 徽章）、**条件子键 `#4` `used_fields`**（表达式校验存在：为空数组 `[]` 显示 `无本类型字段（[]）`，非空列出字段标识符序列；自然语言校验省略显示 `-`）、判定时机 `when`（主行显示 `when.trigger`；**条件子键 `#5` `when.after_field`** 存在时显示 `锚定字段：<after_field>`；**条件子键 `#6` `when.condition`** 存在时显示 `前置条件：<condition>`）。 |
| **(d) 第 ⑥ 项：可能的递归点** | `五、3`、`五、10`<br>`type_plans[*].recursion_points[*]` | `无可能递归点（recursion_points: []）` | 表格展示：定义位置 `at`、所在字段 `#<field>`、递归点种类 `kind`（`静态类型重入` / `动态复合类型`）、**条件子键 `#7` `target_type`**（`静态类型重入` 存在时展示可点击跳转的 `def/…@版本`；`动态复合类型` 省略显示 `-`）、收敛比较对象 `compare_with`。 |
| **(e) 第 ⑦ 项：重新生成依赖关系** | `五、15`、`G2`<br>`type_plans[*].dependencies[*]` | `无同实例重新生成依赖边（dependencies: []）` | 表格按计划原序（`to_field` 的 `S4` 序，同目标字段内 `动态类型 → 引用 → 传参`）展示：依赖种类 `kind`（`动态类型` / `引用` / `传参` 徽章）、来源种类 `from_kind`（`字段` / `参数`）、**条件子键 `#8` `from_field` / `from_param`**（二选一：字段显示 `<from_field>`，参数显示 `$<from_param>`）、来源路径 `from_path`（拼接显示为 `{seg1.seg2…}`）、受影响目标字段 `#<to_field>`、**条件子键 `#9` `to_param`**（`传参` 存在时显示 `$<to_param>`，其余省略显示 `-`）、**条件子键 `#10` `defined_at`**（`动态类型` 存在时显示 `<defined_at>`，其余省略显示 `-`）。 |

---

## 四、确认依据防覆盖、跨页签互跳、体验一致性与可测试性约定

### 1. 确认依据防覆盖闭环

1. **准备执行（`POST /api/executions/prepare`）**：
   - 前端仅在最近一次 `POST /api/executions/preview` 返回 `HTTP 200` 且 `linked === true` 时缓存预览依据 `{entry_type, plan_json}`；
   - 用户在 `#exec-entry-input` 修改任意字符或清空预览时，前端立即将 `#btn-exec-prepare` 置为 `disabled` 并展示 `#exec-preview-stale-hint` 提示重新预览，从源头杜绝“改了入口类型却直接点保存”；
   - 点击 `#btn-exec-prepare` 发起请求时，请求体固定携带 `expected_preview: {entry_type, plan_json}`，由服务端在共享公平锁与同一写事务内重算核对，不一致返回 `409 PLAN_PREVIEW_STALE` 且零标识消耗。
2. **作废执行（`POST /api/executions/void`）**：
   - 每次打开 `#exec-void-modal` 前均实时读取 `GET /api/executions/detail?execution_id=…`，将最新 `{stage, entry_type, status}` 展示在 `#exec-void-current-card` 并缓存在弹窗上下文中；
   - 点击 `#btn-exec-confirm-void` 时固定携带该 `expected_current`，若弹窗停留期间该执行状态已被并发修改，服务端在公平锁与同一写事务内拦截并返回 `409 EXECUTION_STATE_CHANGED`。

### 2. 跨页签双向互跳与未保存修改离开保护

1. **统一离开保护**：
   - `web/app.js` 导出 `window.BatonApp = { switchTab, requestSwitchTab }`。无论用户点击顶栏 `执行` 页签按钮，还是在 `概念定义 -> 类型浏览` `B2` 点击 `#btn-tl-jump-exec-preview`，凡当前激活页签为 `concepts` 且 `设计与草稿` 存在未保存草稿改动时，一律经 `BatonTypeLibrary.confirmBeforeLeave` 弹出 `#tl-unsaved-confirm-modal` 二次确认，未确认前绝不切换页签或丢失编辑态。
2. **正向与反向精准落地**：
   - `概念定义 -> 类型浏览` `B2`（`#btn-tl-jump-exec-preview`）→ 切至 `#tab-executions` 主视图 `#exec-main-view`（写回 `#executions`），填入 `<identifier>@<version>` 并立即发起 `POST /api/executions/preview`；
   - `执行` 页任意类型跳转按钮 `button[data-exec-jump-type="<target>"]` → 切回 `#tab-concepts` 的 `类型浏览` 子页签（写回 `#concepts`），调用 `BatonTypeLibrary.navigateToTypeDetail({ name: target })` 直接打开对应已定稿版本（`def/…@版本`）或内置类型（`def/core/…`）详情。

### 3. 写操作视野内完成提示条（2 个互斥 `.tl-toast-ok` 容器）

沿用 `docs/design/type-library-pages.md` 第十一节第 2 小节的视觉与交互规范，`#tab-executions` 设置 `#exec-main-toast`（`B3` 列表面板顶栏下方）与 `#exec-detail-toast`（`B4` 详情面板顶栏下方）两个 `.tl-toast-ok` 成功提示容器：
- **单条互斥与自动滚入视野**：每次调用 `showExecToast(toastId, message)` 前，先将 `#tab-executions` 内另一个 `.tl-toast-ok` 清空并隐藏（同一时刻最多 1 条可见），解除目标容器 `.hidden` 后立即调用 `scrollIntoView({ behavior: "instant", block: "nearest" })`；常规从列表点击进入详情、从详情点击返回列表或切换顶栏页签时自动清空隐藏。

| 序号 | 写操作 | 触发区块 → 落地区块 | 提示容器 DOM ID | 精确提示文案 | 数据来源（接口 → 字段） |
|---:|---|---|---|---|---|
| 1 | 生成并保存执行计划（准备执行） | B2 → B4 | `#exec-detail-toast` | `已生成并保存执行 <execution_id>（环节 <stage>，入口 <entry_type>）的执行计划。` | `POST /api/executions/prepare` → `execution.execution_id`、`execution.stage`、`execution.entry_type` |
| 2 | 作废执行（无取代标识） | B3/B7 → B3，或 B4/B7 → B4 | `#exec-main-toast`（列表触发）或 `#exec-detail-toast`（详情触发） | `已将执行 <execution_id> 作废。` | `POST /api/executions/void` → `execution.execution_id`（未返回 `superseded_by`） |
| 3 | 作废执行（带取代标识） | B3/B7 → B3，或 B4/B7 → B4 | `#exec-main-toast`（列表触发）或 `#exec-detail-toast`（详情触发） | `已将执行 <execution_id> 作废（由 <superseded_by> 取代）。` | `POST /api/executions/void` → `execution.execution_id`、`execution.superseded_by` |

### 4. `#exec-void-modal` 固定底栏、滚动复位与键盘焦点循环接管

沿用 `docs/design/type-library-pages.md` 第十一节第 3–4 小节的弹窗体验规范：
1. **固定底栏与独立滚动复位**：`#exec-void-modal` 内部的 `.modal` 容器附加 `.tl-modal-sticky-shell`，中间说明文字、`#exec-void-error`、`#exec-void-current-card` 与 `#exec-void-superseded-by` 表单行包裹在 `#exec-void-modal-body`（`.tl-modal-scroll-body`）内独立纵向滚动，底部 `.modal-actions`（`取消` 与 `#btn-exec-confirm-void`）固定在弹窗底栏首屏可见；每次打开弹窗解除 `.hidden` 后立即将 `#exec-void-modal-body.scrollTop`（及 `.modal` 自身 `scrollTop`）重置为 `0`。
2. **键盘焦点接管与 `Tab`/`Shift+Tab` 循环陷阱**：打开 `#exec-void-modal` 时立即对弹窗内首个可聚焦控件调用 `focus({ preventScroll: true })`（采用与 `type-library.js` 完全一致的 5 类不可达节点排除规则：排除 `:disabled`、`tabIndex < 0`、`.hidden` 或隐藏样式、关闭 `<details>` 非直接 `<summary>` 后代及 0 尺寸节点）；在 `#exec-void-modal` 可见期间监听 `keydown` 闭环拦截 `Tab` / `Shift+Tab`（含点击弹窗标题、说明文字或 `.modal-backdrop` 遮罩导致焦点落到弹窗外时强制拉回首项/末项），确保键盘焦点绝不泄漏至遮罩后方的页面按钮（与 `type-library.js` 的 10 个概念定义白名单弹窗各自按自身可见态激活，互不冲突）。

### 5. 前端可测试性约定（`AGENTS.md` 第 4 节）与初始空库冒烟兼容

1. **可点击元素与危险操作标记**：
   - 新增的所有可点击控件均采用标准 `<button type="button">`、`<select>` 或 `<summary>`（包括列表内切换操作、全部类型互跳按钮 `button[data-exec-jump-type]`、被取代执行跳转按钮及展开原始 JSON 的 `<summary>`；列表行 `<tr>` 另带 `data-clickable="true"`）；
   - 全部 3 处危险作废按钮（`B3` 列表行内 `作废执行` 按钮、`B4` 详情顶栏 `#btn-exec-detail-void`、`B7` 弹窗 `#btn-exec-confirm-void`）均显式标注 `data-danger="true"`。
2. **静态资源版本串同步刷新**：
   - 前端新增 `web/executions.js` 并更新 `web/styles.css`、`web/type-library.js`、`web/app.js` 时，同步刷新 `web/index.html` 中对应静态资源的 `?v=` 版本查询串。
3. **初始空库态下与 `ConsoleSmokeTest` 自动遍历爬虫兼容**：
   - 初始空库（仅 14 个内置类型、0 个已定稿静态类型、0 条执行记录）切换到 `#tab-executions` 时，仅发出只读 `GET /api/type-library/types`（`200`）与 `GET /api/executions`（`200`）；
   - 前置条件未满足的控件（空候选 `#exec-entry-select`、空输入时的 `#btn-exec-preview`、未获得通过态预览时的 `#btn-exec-prepare`、无筛选条件时的 `#btn-exec-filter-reset`）均处于 `disabled` 状态；
   - 初始可见且启用的 `#exec-filter-status` 与 `#btn-exec-refresh-list` 在交互时均请求合法只读接口返回 `200` 并更新计数/列表视图，确保全页签自动点击遍历 100% 产生可观测响应且零错误请求。
