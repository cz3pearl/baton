# 执行计划查看页面设计

> 日期：2026-12-18（步骤 5.9 原位扩展阶段 5 执行启动续跑与五维运行态查看页）
> 依据：《元逻辑》（版本/文件见 `AGENTS.md` 第 5 节）一、1–3，五、1–9，五、10–12（G1–G4），五、14–16，六，七 V9；执行计划快照与运行态格式 `docs/tests/README.md` 第三节第 7–9 小节；阶段 3 里程碑复盘 `docs/milestones/stage-3.md` 第四节 4.2；用户拍板决定 `docs/process/decisions.md`（`DEC-20261218-01` 的 `Q1-A`、`Q2-A`，`DEC-20261227-01` 的 `Q1-A`、`Q2-A`、`Q3-A`，以及 `DEC-20261216-02`、`DEC-20261226-01`）；链接与执行计划接口设计 `docs/design/execution-plan-api.md`；类型库页面设计 `docs/design/type-library-pages.md`
> 对应计划：实施计划（版本/文件见 `AGENTS.md` 第 5 节）第四节第 3.4 步、第 5.9 步

---

## 一、页面定位、导航入口与十个用户目标（`G1`–`G10`）

### 1. 顶栏入口、双向互跳与验证台边界（`DEC-20261218-01` `Q1-A`、`DEC-20261227-01` `Q3-A`）

1. **顶栏独立一级业务页签 `执行`**：
   - 在控制台顶栏 `.tab-nav` 中，于 `概念定义` 之后、`AI模型` 之前新增独立一级页签 **`执行`**（`button[data-tab="executions"]` → 面板 `#tab-executions`，地址 `#executions`，脚本 `web/executions.js`）。
   - 地址路由仅在页面初次加载时读取一次 `window.location.hash`：`#executions` 与 `#executions/<子路径>` 直接激活 `#tab-executions`（不注册 `hashchange` 监听，保持与未保存草稿离开保护解耦）；页内切换到 `执行` 页签时将地址写回 `#executions`。
   - 步骤 `3.4` 在此页签承载单环节链接校验与计划预览、带确认依据准备执行并保存计划、执行记录列表筛选、已保存 `baton-plan/1` 快照七项结构化查看及未结束执行作废；步骤 `5.9` 在同一页签详情视图增量扩展录入原始数据素材启动执行、从暂停或模型失败处增量继续执行，以及五维运行态只读查看（实例树与按值渲染句、已作废历史实例与未归属片段、素材原文 1-based Unicode 码点高亮、多层级状态与问题清单及因果链、AI 调用记录）；后续步骤 `6.2`（引导与回答）、`8.1`（多环节执行链）继续在同一页签演进。
2. **与 `概念定义 -> 类型浏览` 已定稿静态类型详情双向互跳**：
   - 在 `概念定义 -> 类型浏览` 单类型详情顶栏（`B2` `#tl-detail-header`）对已定稿静态类型版本提供 **`预览执行计划`** 按钮（`#btn-tl-jump-exec-preview`），一键带入该 `<identifier>@<version>` 跳至 `执行` 页签并自动触发只读链接校验与计划预览；
   - 在 `执行` 页签的列表、执行详情、`L1`/`L2` 问题目标、`baton-plan/1` 结构化计划以及运行态复合实例类型与问题校验定义位置中，所有已定稿静态类型版本（`def/…@版本`）与内置类型（`def/core/…`）均提供可点击跳转按钮，一键切回 `概念定义 -> 类型浏览` 打开对应精确版本或内置类型详情。
3. **验证台第 5–8 层保持通用展示**：
   - 验证台（`#tab-workbench`）第 5–8 层保持现有通用可折叠 JSON 结果树与格式化 JSON 视图，不在验证台中重复维护第二套执行计划或执行查看结构化面板。

### 2. 用户目标清单（`G1`–`G10`）

| 目标编号 | 目标 | 核心回答与解决的问题 |
|---|---|---|
| **G1** | **校验链接并暴露阻塞问题** | 选定某个已定稿静态类型版本 `def/…@版本` 后，它的整棵 `V2` 依赖树能否通过 `L1`（每个依赖类型存在且已定稿）与 `L2`（同一类型在整棵树中只有一个版本）？若未通过，具体是哪条规则、在哪个定义位置出了什么问题、交给谁处理？ |
| **G2** | **逐项核对执行计划 7 项内容** | 链接通过推导出的（或历史执行保存的）`baton-plan/1` 执行计划中，依赖树包含哪些静态类型版本（`D1`）、有哪些动态类型槽位与使用处 `D2` 预解析传参、各类型依据参数按值还是按引用传递（`S10`）、字段按什么 `S4` 顺序处理及各自采用何种填写方式、每条校验由谁在何时按什么条件判定、哪些复合字段是可能递归点、同实例内有哪些重新生成依赖边？原始规范 JSON 全文长什么样？ |
| **G3** | **带确认依据准备执行并保存计划** | 如何在看清通过态预览计划后，输入环节标识 `stage` 并携带当前预览快照依据（`expected_preview`）原子创建执行记录（根实例标识即执行标识，状态 `"已就绪"`）并持久化计划快照？如何在输入改动未重预览或库状态并发变化时阻断盲目落库，并在成功后于视野内给出明确反馈？ |
| **G4** | **浏览执行记录并追溯不可变快照（`V9`）** | 库里有哪些执行记录（执行标识/根实例标识、环节标识、入口类型版本、状态、结局、取代关系、是否有计划快照、时间戳）？如何按状态与关键词筛选？事后类型库发生标为不再推荐、定稿升版级联或该执行被作废后，如何从 `run_plan.plan_json` 原样查看当时固化的执行计划快照并一键跳回对应静态类型版本详情？ |
| **G5** | **安全作废未结束执行并验证 `V9`** | 如何在看清未结束执行的当前最新状态（携带确认依据 `expected_current` 防并发状态改变）并可选记录取代执行标识 `superseded_by` 的前提下安全作废执行，且在作废后闭环确认全局标识不复用（`G3`）、原已保存执行计划快照完整保留可读（`V9`）？ |
| **G6** | **录入素材启动执行与中断后增量继续执行** | 如何在 `"已就绪"` 执行详情录入 1 份或多份原始数据素材（支持 `"原始数据"` / `"用户补充"` 来源）、选择可用启用模型实例（或默认采用系统默认可用模型）并携带 `expected_current` 确认依据启动抽取？对含阶段 7 未实现动态类型或阶段 8 未绑定入口依据参数的计划如何在界面前置明确提示并禁用启动？当执行停在 `"执行中"`（含调用期模型失败 `502` 中断留痕后）时，如何携带最新 `expected_current` 增量继续执行并在成功后于视野内看到明确提示？ |
| **G7** | **查看复合实例树、按值渲染句、历史已作废实例与未归属片段** | 如何以当前存活根实例为根层级化展开活跃复合实例树，查看服务端单源按值渲染完整句子（含未就绪槽位 `（待补：<字段名>）` 与嵌套去末尾单个句末点号）、`S4` 顺序全部字段与列表项的状态及提取结果（字面量、下层子实例、引用目标、出处种类与素材位置）？在矛盾或遗漏触发重新生成后，如何对照查看已作废历史实例（含作废原因 `void_reason` 与跳往取代实例 `voided_by`）以及 `run_unassigned` 未归属素材片段三态（`待汇总` / `已消去` / `已上报`）汇总记录？ |
| **G8** | **查看素材原文并按 1-based Unicode 码点精确高亮出处** | 如何完整阅读本执行已登记的 `src/d1`、`src/d2`… 素材全文（含来源、码点字符数 `char_count`、替换链与登记时间）？点击任意实例关联素材、字段/列表项出处、问题候选项出处/判断证据或未归属片段位置时，如何自动定位对应文档并严格按规范 `一、3` 的 **1-based 闭区间 Unicode 码点**精确切分高亮原文（确保含 `🚀` 等四字节非 BMP 表情符号零 UTF-16 代理对偏移，支持同文档多区间/重叠区间安全合并与清除高亮）？ |
| **G9** | **检视多层级状态与问题清单及因果链** | 如何一目了然查看执行级、实例级、字段/列表项级与未归属级状态徽章？如何按状态/结局筛选问题清单（`p1`、`p2`…），查看发现位置（校验定义位置跳转或核验名）、系统表达式计算或判断结论/理由/证据、完整处理经过 `steps`、交出去向 `hand_to` 与结局 `outcome`，并支持点击问题实例位置跳回实例树节点、点击 `cause_problem_id`（`p1 ↔ p2`）沿重新生成因果链双向跳转？ |
| **G10** | **检视 AI 调用记录、缓存命中与提示词/回复全文** | 如何查看本执行关联的全部 `ai_call_log` 汇总统计（总调用、命中缓存、实际调模型、成功、失败），按状态与缓存命中筛选，查看序号、调用种类、提示词模板版本、模型实例（通道类型 / 模型 ID）、剥离实例标识的 SHA-256 指纹、关联实例位置（可点击定位实例树）、状态、实测耗时 `duration_ms` 与字面时间，并展开核对完整 `prompt`、`reply` 与失败 `error_message`？ |

---

## 二、视图结构、具名区块划分与接口字段映射（`B1`–`B7`，及详情纵向布局与阶段 3 复盘改进）

`#tab-executions` 面板下设两个互斥视图：**主视图**（`#exec-main-view`，上方为链接预览与准备执行面板 `#exec-preview-panel`，下方为执行记录列表面板 `#exec-list-panel`）与**单条执行、运行态及计划快照详情视图**（`#exec-detail-panel`），配套页面底部作废执行确认弹窗 `#exec-void-modal`。其中步骤 `3.4` 划分 7 个基础具名区块（`B1`–`B7`，见下表），步骤 `5.9` 在 `#exec-detail-panel` 内增量扩展 6 个运行态具名区块（`B8`–`B13`，详见第五节），合计 13 个具名区块。页面展示的每一项数据均严格来自接口返回字段，前端不做猜测性重算。

### 1. 阶段 3 复盘两项页面体验改进与 `#exec-detail-panel` 纵向兼容布局（步骤 5.9 落地）

1. **准备执行落库后自动收起主视图预览区（阶段 3 复盘 `4.2` 第 1 条）**：
   - 在 `web/executions.js` 的 `runPrepareExecution()` 中，当 `POST /api/executions/prepare` 返回 `HTTP 200` 后，先调用 `clearPreviewState()` 自动清空并隐藏主视图 `#exec-preview-result-box` 与 `#btn-exec-clear-preview`，再切换打开新执行的 `#exec-detail-panel` 详情视图；当用户点击 `#btn-exec-back`（`← 返回执行列表`）回到主视图时，首屏直接展示 `#exec-list-panel` 执行记录列表而不再被已完成落库的旧长预览面板遮挡。
2. **表格窄列表头与短状态徽章不折行（阶段 3 复盘 `4.2` 第 2 条）**：
   - 在 `web/styles.css` 中对 `#tab-executions table th`、`.exec-badge` 以及状态、结局、规则等窄列统一加 `white-space: nowrap`，消除长入口类型行挤压导致的短状态徽章与窄列表头折行。
3. **`#exec-detail-panel` 纵向布局（100% 保留 `B4`、`B5`、`B6` 直显结构与选择器）**：
   - **顶栏 `#exec-detail-header`（`B4`）**：保留 `#btn-exec-back`、`#exec-detail-title`、`#exec-detail-badges`、`#btn-exec-repreview-entry`、`#btn-exec-detail-void[data-danger="true"]`，并在右侧操作区新增 `#btn-exec-detail-refresh`（**`刷新运行态`** 按钮，重新拉取详情、计划快照与运行态快照）；
   - **视野内完成提示条与元数据网格（`B4`）**：紧接顶栏下方的 `#exec-detail-toast`（`.tl-toast-ok`）与 `#exec-detail-meta-grid`（保留既有全部元数据字段不变；当 `active_root_instance_id` 因根实例重新生成与初始 `root_instance_id` 不同时，一并标注当前存活根实例标识及位置）；
   - **运行态查看容器 `#exec-runtime-section`（新增 `B8`–`B13`，详见第五节）**：依次纵向排列 `B8` 启动/继续执行操作区（`#exec-action-box`）、`B9` 素材原文与 1-based Unicode 码点高亮区（`#exec-materials-box`）、`B10` 活跃复合实例树与按值渲染句子区（`#exec-instances-box`）、`B11` 已作废历史实例与未归属片段汇总区（`#exec-history-unassigned-box`）、`B12` 问题清单区（`#exec-problems-box`）与 `B13` AI 调用记录区（`#exec-ai-logs-box`）；当执行尚未启动且无运行数据时，`B9`–`B13` 以紧凑单行空态呈现，不挤压下方计划快照视图；
   - **执行计划快照区（`B5`、`B6` 保持直显可交互）**：下方紧接既有 `#exec-detail-no-plan-note`、`#exec-detail-plan-box`（`B5` 七项结构化计划视图，在有计划的执行详情中保持直显可点击，不移入默认隐藏的子页签）与 `#exec-detail-raw-json-details` / `#exec-detail-raw-json-pre`（`B6` 原始规范 JSON，保持直显可展开）。

### 2. 基础具名区块划分与接口字段映射（`B1`–`B7`）

| 区块 | DOM 标识 | 服务目标 | 展示内容（正常态 / 空态 / 错误态）与交互动作 | 数据来源（HTTP 接口 → 返回字段） |
|---|---|---|---|---|
| **B1 入口类型选择与只读链接/计划预览栏** | `#exec-preview-panel` 顶栏<br>（含 `#exec-entry-select`、`#exec-entry-input`、`#btn-exec-preview`、`#btn-exec-clear-preview`、`#exec-preview-api-error`） | **G1、G2** | 1. **候选下拉 `#exec-entry-select`**：汇总库中全部已定稿静态类型的各个历史定稿版本（按 `identifier` 升序、版本号降序排列，注明中文名称及 `（最新）` 或 `（不再推荐）`）；当库中尚无任何已定稿静态类型时，仅显示空态占位项并将下拉框置为 `disabled`。<br>2. **入口版本输入框 `#exec-entry-input`**：选择下拉项时自动填入 `<identifier>@<version>`；同时支持手工输入任意字符串（用于测试不存在版本的 `L1` 或非法写法的 `400` 拦截）。输入非空白时启用 `#btn-exec-preview`（`预览执行计划`），为空白时置为 `disabled`。<br>3. **清空/收起按钮 `#btn-exec-clear-preview`**：仅在存在已展示的预览结果或接口报错时显示，点击清空当前预览状态。<br>4. **接口错误态 `#exec-preview-api-error`**：当请求因词法不合法、内置类型或不带版本号返回 `400` 时，原样展示服务端 `{error, message}` 并隐藏下方预览结果区。 | 1. 候选类型与版本清单：<br>• `GET /api/type-library/types` → `types[*].identifier`、`name`、`category`、`latest_version`、`deprecated`<br>• 存在多版本类型时结合 `GET /api/type-library/versions?identifier=…` → `versions[*].version`、`name`、`deprecated`<br>2. 执行只读预览：<br>• `POST /api/executions/preview`（请求 `{"entry_type": "def/…@版本"}`；报错读取 `{error, message}`） |
| **B2 链接校验结果与准备执行确认栏** | `#exec-preview-result-box`<br>（含 `#exec-link-banner`、`#exec-link-problems-wrap`、`#exec-link-problems-tbody`、`#exec-prepare-bar`、`#exec-stage-input`、`#exec-preview-stale-hint`、`#btn-exec-prepare`、`#exec-prepare-error`） | **G1、G3** | `POST /api/executions/preview` 返回 `HTTP 200` 后显示：<br>1. **链接未通过态（`linked === false`）**：`#exec-link-banner`（错误警示样式）显示 **`链接校验未通过（结局：执行未开始，共 N 处问题）`**；展开 `#exec-link-problems-wrap` 表格逐行列出全部 `L1` / `L2` 问题（列：规则 `rule`、问题种类 `kind`、定义位置 `at`、问题详情［`L1` 显示不可用目标 `target`；`L2` 显示冲突类型 `conflict_type` 及冲突版本集合 `versions`］、交出方向 `hand_to`、结局 `outcome`；其中库中存在的静态类型版本提供跳转按钮）；隐藏计划视图与准备栏，`#btn-exec-prepare` 保持 `disabled`。<br>2. **链接通过态（`linked === true`）**：`#exec-link-banner`（通过样式）显示 **`链接校验通过（入口 <entry_type>，依赖树共 M 个已定稿静态类型）`**；展开 `#exec-prepare-bar`（环节标识输入框 `#exec-stage-input` + **`生成并保存执行计划`** 按钮 `#btn-exec-prepare`）及下方同源渲染的 B5 + B6 预览计划。<br>3. **确认依据防盲交与防覆盖联动**：当且仅当存在通过态预览、`#exec-entry-input` 当前值与预览 `entry_type` 逐字一致且 `#exec-stage-input` 非空时，`#btn-exec-prepare` 启用；若预览后用户改动了 `#exec-entry-input`，立即显示 `#exec-preview-stale-hint`（**`入口类型已改动，请重新点击“预览执行计划”后再保存`**）并将 `#btn-exec-prepare` 置为 `disabled`。提交必带 `expected_preview: {entry_type, plan_json}`；若报 `409 PLAN_PREVIEW_STALE`，在 `#exec-prepare-error` 显示 **`预览结果已过期，请重新点击“预览执行计划”刷新后再保存`** 并将 `#btn-exec-prepare` 置为 `disabled`；其余报错原样显示 `{error, message}`。保存成功后自动调用 `clearPreviewState()` 清空并收起主视图 `#exec-preview-result-box`，打开该新执行的详情视图，在 `#exec-detail-toast` 显示完成提示并自动滚入视野。 | 1. `POST /api/executions/preview`：<br>• 未通过：`linked`（`false`）、`outcome`、`problems[*].rule`、`kind`、`at`、`target`（`L1`）、`conflict_type` & `versions[*]`（`L2`）、`hand_to`、`outcome`<br>• 通过：`linked`（`true`）、`entry_type`、`dependencies[*]`、`plan`、`plan_json`<br>2. `POST /api/executions/prepare`（携带 `stage`、`entry_type`、`expected_preview`）：<br>• `linked`、`execution.execution_id`、`execution.stage`、`execution.entry_type`、`plan`、`plan_json`（失败读取 `{error, message}`） |
| **B3 执行记录列表与筛选栏** | `#exec-list-panel`<br>（含 `#exec-main-toast`、`#exec-list-count`、`#exec-filter-status`、`#exec-filter-keyword`、`#btn-exec-filter-reset`、`#btn-exec-refresh-list`、`#exec-list-table`、`#exec-list-tbody`） | **G4、G5** | 1. **筛选与工具栏**：`#exec-filter-status` 按 `全部状态` / `已就绪` / `执行中` / `已结束` / `已创建` 请求服务端筛选；`#exec-filter-keyword` 按执行标识 `execution_id`、环节标识 `stage`、入口类型 `entry_type` 或中文名 `entry_type_name` 做前端大小写不敏感子串过滤；无任何筛选条件时 `#btn-exec-filter-reset` 置为 `disabled`，有筛选条件时启用；`#btn-exec-refresh-list` 重新拉取执行列表与候选类型；`#exec-list-count` 显示当前匹配数 / 当前状态总数；面板顶栏下方设 `#exec-main-toast`（`.tl-toast-ok`）展示主列表作废完成提示。<br>2. **列表表格与空态**：按服务端 `id DESC` 顺序展示各列：执行标识（`execution_id`，附注 `根实例: <root_instance_id>`）、环节标识 `stage`、入口类型版本（`entry_type` + `entry_type_name`，附跳往类型详情按钮）、运行状态 `status` 徽章、执行结局 `outcome`（未结束显示 `-`；已作废且带 `superseded_by` 时附 `取代: <superseded_by>`）、计划快照（`has_plan` 为 `true` 显示 `已保存`，`false` 显示 `无计划`）、创建时间 `created_at`、结束时间 `ended_at`（未结束显示 `-`）、操作列（`查看计划`［`has_plan === false` 时显示 `查看记录`］按钮进入 B4 详情；当 `status !== "已结束"` 时另显示带 `data-danger="true"` 的 **`作废执行`** 按钮打开 B7 弹窗；行本身亦带 `data-clickable="true"` 点击非按钮区进入详情）。空库或无匹配记录时在 `#exec-list-tbody` 显示明确空态：**`当前没有匹配的执行记录；可在上方选择已定稿静态类型预览并生成执行计划。`**。 | `GET /api/executions[?status=…]`：<br>• `executions[*].execution_id`<br>• `executions[*].root_instance_id`<br>• `executions[*].stage`<br>• `executions[*].entry_type`<br>• `executions[*].entry_type_name`<br>• `executions[*].status`<br>• `executions[*].outcome`<br>• `executions[*].superseded_by`<br>• `executions[*].has_plan`<br>• `executions[*].created_at`<br>• `executions[*].updated_at`<br>• `executions[*].ended_at` |
| **B4 单条执行详情顶栏与元数据卡片** | `#exec-detail-panel` 顶部<br>（含 `#exec-detail-header`、`#btn-exec-back`、`#exec-detail-title`、`#exec-detail-badges`、`#btn-exec-detail-refresh`、`#btn-exec-repreview-entry`、`#btn-exec-detail-void`、`#exec-detail-toast`、`#exec-detail-meta-grid`、`#exec-detail-no-plan-note`） | **G4、G5、G9** | 1. **详情顶栏**：`← 返回执行列表`（`#btn-exec-back`）切回 `#exec-main-view`；展示执行标识 `execution_id`、`status` 状态徽章、已结束时的 `outcome` 结局徽章；右侧操作区提供 **`刷新运行态`**（`#btn-exec-detail-refresh`，重新拉取当前执行的详情、计划快照与运行态快照）、**`以此入口重新预览`**（`#btn-exec-repreview-entry`，返回主视图并对该 `entry_type` 按当前最新类型库状态发起预览）以及仅当 `status !== "已结束"` 时显示的带 `data-danger="true"` 的 **`作废执行`**（`#btn-exec-detail-void`）；顶栏下方设 `#exec-detail-toast`（`.tl-toast-ok`）。<br>2. **元数据卡片 `#exec-detail-meta-grid`**：逐项展示执行标识 `execution_id`、根实例标识 `root_instance_id`（附规范根实例位置 `inst/<stage>[<root_instance_id>]`；当运行态存在 `active_root_instance_id` 且因根实例重新生成与 `root_instance_id` 不同时，同时标注当前存活根实例 `active_root_instance_id` 及 `inst/<stage>[<active_root_instance_id>]`）、环节标识 `stage`、入口类型版本 `entry_type`（含 `entry_type_name` 与跳回类型版本详情按钮）、运行状态 `status`、执行结局 `outcome`（无则 `-`）、被取代执行 `superseded_by`（存在时渲染为可点击按钮一键切换到该取代执行详情，无则 `-`）、创建时间 `created_at`、更新时间 `updated_at`、结束时间 `ended_at`（无则 `-`）（以上时间戳均仅将 `T` 替换为空格原样展示，不做 `Date` 时区换算）；有计划快照时一并展示快照格式 `format_version`、快照保存时间 `plan_created_at`，并固定显示来源说明：**`快照来源：原样读取自 run_plan.plan_json（V9 固化保留，不随当前类型库重算）`**。<br>3. **无计划空态 `#exec-detail-no-plan-note`**：当 `execution.has_plan === false` 时显示 **`该执行处于“<status>”状态，未保存执行计划快照。`**，并隐藏下方 B5 与 B6。 | 1. `GET /api/executions/detail?execution_id=…`：<br>• `execution.*`（全部元数据与 `has_plan`）<br>2. 当 `execution.has_plan === true` 时读取 `GET /api/executions/plan?execution_id=…`：<br>• `execution.*`<br>• `format_version`<br>• `plan_created_at`<br>• `plan`<br>• `plan_json`<br>3. `GET /api/executions/runtime?execution_id=…`：<br>• `active_root_instance_id`（可选） |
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

### 1. 确认依据防覆盖与调用期 `502` 自动刷新留痕闭环

1. **准备执行（`POST /api/executions/prepare`）**：
   - 前端仅在最近一次 `POST /api/executions/preview` 返回 `HTTP 200` 且 `linked === true` 时缓存预览依据 `{entry_type, plan_json}`；
   - 用户在 `#exec-entry-input` 修改任意字符或清空预览时，前端立即将 `#btn-exec-prepare` 置为 `disabled` 并展示 `#exec-preview-stale-hint` 提示重新预览，从源头杜绝“改了入口类型却直接点保存”；
   - 点击 `#btn-exec-prepare` 发起请求时，请求体固定携带 `expected_preview: {entry_type, plan_json}`，由服务端在共享公平锁与同一写事务内重算核对，不一致返回 `409 PLAN_PREVIEW_STALE` 且零标识消耗。
2. **作废执行（`POST /api/executions/void`）**：
   - 每次打开 `#exec-void-modal` 前均实时读取 `GET /api/executions/detail?execution_id=…`，将最新 `{stage, entry_type, status}` 展示在 `#exec-void-current-card` 并缓存在弹窗上下文中；
   - 点击 `#btn-exec-confirm-void` 时固定携带该 `expected_current`，若弹窗停留期间该执行状态已被并发修改，服务端在公平锁与同一写事务内拦截并返回 `409 EXECUTION_STATE_CHANGED`。
3. **启动执行（`POST /api/executions/start`）与继续执行（`POST /api/executions/resume`）**：
   - `web/executions.js` 顶层闭包在与既有 `currentDetailExecution` 同级处维护 `currentDetailPlanSnapshot`（缓存 `openExecutionDetail` 拉取的当前计划快照对象）与 `currentDetailRuntime`（缓存当前运行态快照对象）；
   - 点击 `B8` 的 `#btn-exec-start` 或 `#btn-exec-resume` 时，请求体固定从 `currentDetailExecution` 取当前 `{stage, entry_type, status}` 作为 `expected_current` 一并提交；若期间该执行已被并发启动、继续或作废，服务端在公平锁与单连接 `FOR UPDATE` 行锁内无条件回滚并返回 `409 EXECUTION_STATE_CHANGED`；
   - **`200` 成功与调用期 `502`（及非 `2xx`）自动拉取刷新留痕联动**：
     - 当 `/start` 或 `/resume` 返回 `HTTP 200` 时：清空并隐藏 `#exec-action-error`，直接用响应返回的完整运行态快照更新 `currentDetailExecution` 与 `currentDetailRuntime` 重绘详情视图（`B4` 与 `B8`–`B13`），并按本节第 3 小节映射表调用 `showExecToast("exec-detail-toast", msg)` 在当前视口内展示完成提示条；
     - 当返回非 `2xx`（特别是调用期模型失败 `502 AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID`——此时服务端已提交 `"执行中"` 状态、已登记素材、前序已确认实例字段与末尾 `FAILED` `ai_call_log`——或 `409 EXECUTION_STATE_CHANGED`）时：一律调用 `hideAllExecToasts()` 确保 `#exec-detail-toast` 保持隐藏（绝不显示成功 `.tl-toast-ok`），在 `#exec-action-error` 错误横幅展示服务端错误码与原因的同时，**立即自动重新拉取 `GET /api/executions/detail` 与 `GET /api/executions/runtime` 刷新详情页各区块（保留 `#exec-action-error` 错误横幅可见不清除）**，使最新 `expected_current`（如 `"执行中"`）、`#exec-resume-form`、已确认前序字段与 `B13` 中默认展开 `error_message` 的末尾 `FAILED` 调用记录即刻呈现，用户修复模型配置后可直接点击 `继续执行`。

### 2. 跨页签双向互跳与未保存修改离开保护

1. **统一离开保护**：
   - `web/app.js` 导出 `window.BatonApp = { switchTab, requestSwitchTab }`。无论用户点击顶栏 `执行` 页签按钮，还是在 `概念定义 -> 类型浏览` `B2` 点击 `#btn-tl-jump-exec-preview`，凡当前激活页签为 `concepts` 且 `设计与草稿` 存在未保存草稿改动时，一律经 `BatonTypeLibrary.confirmBeforeLeave` 弹出 `#tl-unsaved-confirm-modal` 二次确认，未确认前绝不切换页签或丢失编辑态。
2. **正向与反向精准落地**：
   - `概念定义 -> 类型浏览` `B2`（`#btn-tl-jump-exec-preview`）→ 切至 `#tab-executions` 主视图 `#exec-main-view`（写回 `#executions`），填入 `<identifier>@<version>` 并立即发起 `POST /api/executions/preview`；
   - `执行` 页任意类型跳转按钮 `button[data-exec-jump-type="<target>"]`（含列表、详情元数据、`L1`/`L2` 问题、`baton-plan/1` 计划卡片、`B10`/`B11` 复合实例节点类型名及 `B12` 问题校验定义位置）→ 切回 `#tab-concepts` 的 `类型浏览` 子页签（写回 `#concepts`），调用 `BatonTypeLibrary.navigateToTypeDetail({ name: target })` 直接打开对应已定稿版本（`def/…@版本`）或内置类型（`def/core/…`）详情。

### 3. 写操作视野内完成提示条（2 个互斥 `.tl-toast-ok` 容器）

沿用 `docs/design/type-library-pages.md` 第十一节第 2 小节的视觉与交互规范，`#tab-executions` 设置 `#exec-main-toast`（`B3` 列表面板顶栏下方）与 `#exec-detail-toast`（`B4` 详情面板顶栏下方）两个 `.tl-toast-ok` 成功提示容器：
- **单条互斥与自动滚入视野**：每次调用 `showExecToast(toastId, message)` 前，先调用 `hideAllExecToasts()` 将 `#tab-executions` 内所有 `.tl-toast-ok` 清空并隐藏（同一时刻最多 1 条可见），解除目标容器 `.hidden` 后立即调用 `scrollIntoView({ behavior: "instant", block: "nearest" })`；常规从列表点击进入详情、从详情点击返回列表或切换顶栏页签时自动清空隐藏。
- **非 `2xx`（含 `502` 调用失败）严禁显示成功提示条**：当 `POST /api/executions/start` 或 `POST /api/executions/resume` 返回非 `2xx`（含 `502 AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID`、`409`、`404`、`400`）时，一律调用 `hideAllExecToasts()` 保持 `#exec-detail-toast` 隐藏，仅在 `#exec-action-error` 展示错误横幅。

| 序号 | 写操作 | 触发区块 → 落地区块 | 提示容器 DOM ID | 精确提示文案 | 数据来源（接口 → 字段） |
|---:|---|---|---|---|---|
| 1 | 生成并保存执行计划（准备执行） | B2 → B4 | `#exec-detail-toast` | `已生成并保存执行 <execution_id>（环节 <stage>，入口 <entry_type>）的执行计划。` | `POST /api/executions/prepare` → `execution.execution_id`、`execution.stage`、`execution.entry_type` |
| 2 | 作废执行（无取代标识） | B3/B7 → B3，或 B4/B7 → B4 | `#exec-main-toast`（列表触发）或 `#exec-detail-toast`（详情触发） | `已将执行 <execution_id> 作废。` | `POST /api/executions/void` → `execution.execution_id`（未返回 `superseded_by`） |
| 3 | 作废执行（带取代标识） | B3/B7 → B3，或 B4/B7 → B4 | `#exec-main-toast`（列表触发）或 `#exec-detail-toast`（详情触发） | `已将执行 <execution_id> 作废（由 <superseded_by> 取代）。` | `POST /api/executions/void` → `execution.execution_id`、`execution.superseded_by` |
| 4 | 启动执行（当轮完结） | B8 → B4/B8–B13 | `#exec-detail-toast` | `已启动执行 <execution_id> 并完成运行（状态：<status>，结局：<outcome>）。` | `POST /api/executions/start`（`HTTP 200` 且 `execution.status === "已结束"`）→ `execution.execution_id`、`execution.status`、`execution.outcome` |
| 5 | 启动执行（停在暂停态） | B8 → B4/B8–B13 | `#exec-detail-toast` | `已启动执行 <execution_id>，当前停在“<status>”暂停态（问题 <problems.length> 条）。` | `POST /api/executions/start`（`HTTP 200` 且 `execution.status === "执行中"`）→ `execution.execution_id`、`execution.status`、`problems.length` |
| 6 | 继续执行（续跑完结） | B8 → B4/B8–B13 | `#exec-detail-toast` | `已继续执行 <execution_id> 并完成运行（状态：<status>，结局：<outcome>）。` | `POST /api/executions/resume`（`HTTP 200` 且 `execution.status === "已结束"`）→ `execution.execution_id`、`execution.status`、`execution.outcome` |
| 7 | 继续执行（仍停在暂停态） | B8 → B4/B8–B13 | `#exec-detail-toast` | `已继续执行 <execution_id>，当前仍处于“<status>”暂停态（问题 <problems.length> 条）。` | `POST /api/executions/resume`（`HTTP 200` 且 `execution.status === "执行中"`）→ `execution.execution_id`、`execution.status`、`problems.length` |

### 4. `#exec-void-modal` 固定底栏、滚动复位与键盘焦点循环接管

沿用 `docs/design/type-library-pages.md` 第十一节第 3–4 小节的弹窗体验规范：
1. **固定底栏与独立滚动复位**：`#exec-void-modal` 内部的 `.modal` 容器附加 `.tl-modal-sticky-shell`，中间说明文字、`#exec-void-error`、`#exec-void-current-card` 与 `#exec-void-superseded-by` 表单行包裹在 `#exec-void-modal-body`（`.tl-modal-scroll-body`）内独立纵向滚动，底部 `.modal-actions`（`取消` 与 `#btn-exec-confirm-void`）固定在弹窗底栏首屏可见；每次打开弹窗解除 `.hidden` 后立即将 `#exec-void-modal-body.scrollTop`（及 `.modal` 自身 `scrollTop`）重置为 `0`。
2. **键盘焦点接管与 `Tab`/`Shift+Tab` 循环陷阱**：打开 `#exec-void-modal` 时立即对弹窗内首个可聚焦控件调用 `focus({ preventScroll: true })`（采用与 `type-library.js` 完全一致的 5 类不可达节点排除规则：排除 `:disabled`、`tabIndex < 0`、`.hidden` 或隐藏样式、关闭 `<details>` 非直接 `<summary>` 后代及 0 尺寸节点）；在 `#exec-void-modal` 可见期间监听 `keydown` 闭环拦截 `Tab` / `Shift+Tab`（含点击弹窗标题、说明文字或 `.modal-backdrop` 遮罩导致焦点落到弹窗外时强制拉回首项/末项），确保键盘焦点绝不泄漏至遮罩后方的页面按钮（与 `type-library.js` 的 10 个概念定义白名单弹窗各自按自身可见态激活，互不冲突）。

### 5. 前端可测试性约定（`AGENTS.md` 第 4 节）与初始空库冒烟兼容

1. **可点击元素与危险操作标记**：
   - 新增的所有可点击控件均采用标准 `<button type="button">`、`<select>` 或显式携带 `data-clickable="true"`（包括列表内切换操作、全部类型互跳按钮 `button[data-exec-jump-type]`、被取代执行跳转按钮、`B8`–`B13` 中的启动/继续/添加移除文档/刷新运行态/清除高亮/全部展开收起按钮、素材位置高亮芯片 `button.exec-pos-chip[data-material-pos]`、实例树折叠与跨区块跳转按钮 `button[data-jump-problem]`、筛选 `<select>`，以及展开原始 JSON 与 AI 调用提示词/回复全文的 `<summary data-clickable="true">`；列表行 `<tr>` 另带 `data-clickable="true"`）；
   - 全部 3 处危险作废按钮（`B3` 列表行内 `作废执行` 按钮、`B4` 详情顶栏 `#btn-exec-detail-void`、`B7` 弹窗 `#btn-exec-confirm-void`）均显式标注 `data-danger="true"`。
2. **静态资源版本串同步刷新**：
   - 前端新增或更新 `web/executions.js`、`web/styles.css`、`web/type-library.js`、`web/app.js` 时，同步刷新 `web/index.html` 中对应静态资源的 `?v=` 版本查询串。
3. **初始空库态下与 `ConsoleSmokeTest` 自动遍历爬虫兼容**：
   - 初始空库（仅 14 个内置类型、0 个已定稿静态类型、0 条执行记录）切换到 `#tab-executions` 时，默认停在主视图 `#exec-main-view`（`#exec-detail-panel` 隐藏），仅发出只读 `GET /api/type-library/types`（`200`）与 `GET /api/executions`（`200`）；
   - 前置条件未满足的控件（空候选 `#exec-entry-select`、空输入时的 `#btn-exec-preview`、未获得通过态预览时的 `#btn-exec-prepare`、无筛选条件时的 `#btn-exec-filter-reset`）均处于 `disabled` 状态；
   - 初始可见且启用的 `#exec-filter-status` 与 `#btn-exec-refresh-list` 在交互时均请求合法只读接口返回 `200` 并更新计数/列表视图，确保全页签自动点击遍历 100% 产生可观测响应且零错误请求。

---

## 五、阶段 5 执行查看页运行态区块（`B8`–`B13`）与 Unicode 码点精确高亮规范（计划 5.9）

### 1. 运行态具名区块划分与接口字段映射（`B8`–`B13`）

当用户打开单条执行详情（`#exec-detail-panel`）时，前端并行拉取 `GET /api/executions/detail`、`GET /api/executions/plan`（当 `has_plan === true` 时）与 `GET /api/executions/runtime`（以及可用模型候选列表 `GET /api/ai/instances`），在 `#exec-runtime-section` 内按以下 6 个具名区块渲染运行操作与五维运行态视图：

| 区块 | DOM 标识 | 服务目标 | 正常态 / 空态 / 暂停态 / 错误态展示内容与交互动作 | 数据来源（HTTP 接口 → 返回字段） |
|---|---|---|---|---|
| **B8 启动执行与继续执行操作区** | `#exec-action-box`<br>（含 `#exec-action-error`；`"已就绪"` 态 `#exec-start-form`、`#exec-start-unsupported-banner`、`#exec-raw-docs-list`、`select.exec-raw-doc-source`、`textarea.exec-raw-doc-textarea`、`button[data-action="remove-raw-doc"]`、`#btn-exec-add-raw-doc`、`#exec-start-model-select`、`#btn-exec-start`；`"执行中"` 态 `#exec-resume-form`、`#exec-running-pause-note`、`#exec-resume-model-select`、`#btn-exec-resume`） | **G6** | 1. **`"已就绪"` 态（显示 `#exec-start-form`）**：<br>   • **前置支持性检查**（读取 `currentDetailPlanSnapshot.plan`）：若 `dynamic_slots` 非空或任一字段 `value_kind` 不属于 `{"内置值类型", "静态复合类型", "引用"}`，显示 `#exec-start-unsupported-banner` 说明阶段 7 动态类型暂未支持并将 `#btn-exec-start` 置为 `disabled`；若入口 `type_plan.params` 非空，显示 `#exec-start-unsupported-banner` 说明未绑定入口依据参数暂不支持单环节直接启动并将 `#btn-exec-start` 置为 `disabled`。<br>   • **多素材录入与模型选择**：可启动态提供 `#exec-raw-docs-list`（默认 1 份文档项，每项含来源下拉 `select.exec-raw-doc-source`［`"原始数据"` / `"用户补充"`］、正文框 `textarea.exec-raw-doc-textarea`、`Array.from` 实时 Unicode 码点计数，以及 `>= 2` 项时显示的移除按钮 `button[data-action="remove-raw-doc"]`）、`#btn-exec-add-raw-doc`（`+ 添加素材文档`）、模型实例选择器 `#exec-start-model-select`（默认选中系统默认且可用的选项，同时允许显式选择指定启用可用模型实例）与主按钮 `#btn-exec-start`（**`启动执行`**，正文非空白且计划受支持时启用）。<br>2. **`"执行中"` 态（显示 `#exec-resume-form`）**：展示 `#exec-running-pause-note`（区分“存在待处理字段或前次模型调用失败中断，可点击继续执行增量推进”与“当前停在待引导/受阻状态，等待阶段 6 人工引导介入”）、模型实例选择器 `#exec-resume-model-select` 与主按钮 `#btn-exec-resume`（**`继续执行`**）。<br>3. **`"已创建"` 与 `"已结束"` 态**：隐藏 `#exec-action-box`。<br>4. **错误态与 `502` 自动刷新**：请求失败时调用 `hideAllExecToasts()`，在 `#exec-action-error` 展示 `{error, message}`，并立即重新拉取 `detail` 与 `runtime` 刷新详情（保留 `#exec-action-error` 可见）。 | 1. 前置计划检查：`GET /api/executions/plan?execution_id=…` → `plan.dynamic_slots`、`plan.type_plans[*].params`、`plan.type_plans[*].fields[*].value_kind`<br>2. 模型实例候选：`GET /api/ai/instances` → `instances[*].instanceKey`、`name`、`providerType`、`modelId`、`enabled`、`isDefault`、`available`、`availabilityReason`<br>3. 启动执行：`POST /api/executions/start`（携带 `execution_id`、`expected_current`、`raw_docs`、可选 `model_instance`）<br>4. 继续执行：`POST /api/executions/resume`（携带 `execution_id`、`expected_current`、可选 `model_instance`） |
| **B9 素材原文与 1-based Unicode 码点精确高亮区** | `#exec-materials-box`<br>（含 `#exec-highlight-status-bar`、`#btn-exec-clear-highlight`、文档卡片 `.exec-material-doc-card[data-doc="src/dN"]`、原文容器 `<pre class="exec-material-content" data-doc-content="src/dN">`、高亮标记 `<mark class="exec-source-mark" data-range="起~止">`） | **G8** | 1. **空态（`material_docs.length === 0`）**：紧凑单行展示 **`尚未登记任何素材文档。`**，隐藏 `#exec-highlight-status-bar`。<br>2. **正常态**：按 `doc_no ASC` 逐份渲染 `.exec-material-doc-card[data-doc="src/dN"]`，头部展示文档标识 `src/dN`、`source` 来源徽章（`原始数据` / `用户补充`）、`char_count` 码点字符数、可选替换链 `replaces_doc` / `replaced_by` 与原样字面时间 `created_at`；正文置于 `<pre class="exec-material-content" data-doc-content="src/dN">`，支持点击整篇高亮芯片 `src/dN`。<br>3. **高亮激活态**：点击页内任意素材位置芯片时，顶部 `#exec-highlight-status-bar` 显示当前激活的素材位置集合并启用 `#btn-exec-clear-highlight`（**`清除高亮`**）；目标文档正文按本章第 2 小节 `Array.from(doc.content)` 算法精确包裹 `<mark class="exec-source-mark" data-range="s~e">` 并将首个 `<mark>` 滚入可视区；点击 `#btn-exec-clear-highlight` 清空高亮还原纯文本。 | `GET /api/executions/runtime?execution_id=…`（或 `/start`、`/resume` `200` 响应）：<br>• `material_docs[*].doc`<br>• `material_docs[*].doc_no`<br>• `material_docs[*].source`<br>• `material_docs[*].char_count`<br>• `material_docs[*].replaces_doc`<br>• `material_docs[*].replaced_by`<br>• `material_docs[*].created_at`<br>• `material_docs[*].content` |
| **B10 活跃复合实例树、按值渲染句子与字段明细区** | `#exec-instances-box`<br>（含顶层渲染句框 `#exec-rendered-root-box`、`#btn-exec-tree-expand-all`、`#btn-exec-tree-collapse-all`、树节点 `.exec-inst-node[data-instance-id][data-instance-pos]`、类型跳转 `button[data-exec-jump-type]`、素材芯片 `button.exec-pos-chip[data-material-pos]`、实例渲染句 `.exec-inst-sentence`、字段表 `.exec-inst-fields-table`、问题跳转 `button[data-jump-problem]`） | **G7、G8、G9** | 1. **空态（无存活根实例，即 `!active_root_instance_id`）**：紧凑单行展示 **`当前尚无活跃复合实例（执行启动后在此展示实例树与按值渲染句子）。`**。<br>2. **顶层渲染句与树控制栏**：`#exec-rendered-root-box` 醒目展示存活根实例 `active_root_instance_id` 的服务端单源顶层渲染句子 `rendered_root`；右上角提供 `#btn-exec-tree-expand-all`（`全部展开`）与 `#btn-exec-tree-collapse-all`（`全部收起`）。<br>3. **递归活跃复合实例树**：从 `active_root_instance_id` 出发递归组织 `voided === false` 的复合实例节点 `.exec-inst-node[data-instance-id][data-instance-pos]`：<br>   • **节点头部**：折叠切换按钮、实例标识 `instance_id`、规范实例位置 `position`、`type_metadata[type].name` 中文类型名 + 跳往类型详情按钮 `button[data-exec-jump-type]`、实例状态徽章（`处理中` / `已完成`）、本实例 `materials[*]` 可点击高亮芯片 `button.exec-pos-chip[data-material-pos]`（附来源 `source`）；<br>   • **实例按值渲染句 `.exec-inst-sentence`**：原样输出服务端单源 `rendered_sentence`（前端绝不自行拼接定义句）；<br>   • **`S4` 顺序字段明细表 `.exec-inst-fields-table`**：按 `fields[*]` 顺序逐行展示字段中文名（`type_metadata[type].fields[field].name`）与标识符 `#<field>`、数量（`必填` / `可选` / `列表`）、五种字段状态徽章（`待处理` / `已确认` / `待引导` / `受阻` / `暂缺`；存在 `blocked_by_problem` 时渲染跳往对应问题卡片的 `button[data-jump-problem]`；`暂缺` 时展示 `provided_by` / `provide_when`），以及单值 `result` 或列表 `items[*]` 明细（`item_seq`、`item_id`、`item_position`、列表项状态徽章、字面量 `value` / 下层子实例 `child_instance_id` 定位按钮 / 引用 `ref_position` + `ref_target_id` 定位按钮、出处种类 `source.kind`、可点击高亮的 `source.materials[*]` 芯片及推断 `source.basis_positions[*]` 定位按钮；已确认空可选值或 `0` 项空列表显示明确空值说明）。 | `GET /api/executions/runtime?execution_id=…`（或 `/start`、`/resume` `200` 响应）：<br>• `active_root_instance_id`<br>• `rendered_root`<br>• `type_metadata[type].name`、`sentence`、`fields[fid].name`、`quantity`、`type`、`ref_target`<br>• `instances[*]`（过滤 `voided === false`）：`instance_id`、`position`、`type`、`parent_instance_id`、`parent_field`、`item_seq`、`status`、`materials[*]`、`fields[*]`、`rendered_sentence` |
| **B11 已作废历史实例与未归属素材片段汇总区** | `#exec-history-unassigned-box`<br>（含已作废历史实例区 `#exec-voided-instances-wrap`、卡片 `.exec-voided-inst-card[data-voided-instance-id]`；未归属汇总区 `#exec-unassigned-wrap`、表格体 `#exec-unassigned-tbody`） | **G7、G8、G9** | 1. **已作废历史实例 `#exec-voided-instances-wrap`**：<br>   • 无 `voided === true` 实例时显示紧凑空态 **`无已作废历史实例。`**；<br>   • 存在因矛盾或遗漏重新生成而作废的历史复合实例时，按 `instances` 顺序渲染可折叠 `.exec-voided-inst-card[data-voided-instance-id]`：展示 `instance_id`、`position`、类型跳转按钮、红色 **`已作废`** 徽章、原状态、作废原因 `void_reason`、可点击跳往取代实例的 `voided_by` 按钮、单源 `rendered_sentence` 以及作废前字段快照明细。<br>2. **未归属素材片段汇总表 `#exec-unassigned-wrap`（`#exec-unassigned-tbody`）**：<br>   • `unassigned.length === 0` 时显示紧凑空态 **`无未归属素材片段记录。`**；<br>   • 非空时逐行展示：产生实例 `instance_id`（可点击跳往该活跃或历史实例）、序号 `seq`、可点击高亮原文的素材位置芯片 `position`、三态徽章 `status`（`待汇总` / `已消去` / `已上报`）、处理去向详情（`已消去` 展示消去它的上层实例 `eliminated_by_instance_id` 跳转按钮与字段 `#<eliminated_by_field>`；`已上报` 展示跳往问题卡片的 `reported_problem_id` 按钮）。 | `GET /api/executions/runtime?execution_id=…`（或 `/start`、`/resume` `200` 响应）：<br>• `instances[*]`（过滤 `voided === true`）：`instance_id`、`position`、`type`、`status`、`voided`、`void_reason`、`voided_by`、`materials[*]`、`fields[*]`、`rendered_sentence`<br>• `unassigned[*].instance_id`、`seq`、`position`、`status`、`eliminated`、`eliminated_by_instance_id`、`eliminated_by_field`、`reported_problem_id` |
| **B12 问题清单区** | `#exec-problems-box`<br>（含筛选器 `#exec-problem-filter`、问题卡片 `.exec-problem-card[data-problem-id]`） | **G8、G9** | 1. **筛选栏与空态**：`#exec-problem-filter` 支持按 `全部问题` / `未结（无结局）` / `已重做` / `已解决（自动）` / `转人工（交给用户）` / `交给设计` / `暂缺` / `执行未开始` 过滤；无问题或无匹配项时展示明确空态说明。<br>2. **问题卡片 `.exec-problem-card[data-problem-id]`**：按 `problem_no ASC` 展示：<br>   • **头部**：问题标识 `problem_id`（如 `p1`）、问题种类 `kind` 徽章、`position_kind` + `position`（实例/字段位置渲染为跳往 `B10`/`B11` 对应实例节点的按钮；定义位置渲染为 `button[data-exec-jump-type]`）、交出去向 `hand_to` 徽章与结局 `outcome` 徽章（未完结标 `未结`）；<br>   • **候选项出处 `candidate_sources[*]`**（存在时）：逐个渲染为可点击高亮原文芯片 `button.exec-pos-chip[data-material-pos]`；<br>   • **发现于 `found_at`**：`kind === "校验"` 时展示校验定义位置（含跳往类型详情按钮）与可选 `check_text`；`kind === "核验"` 时展示核验名称 `name`；<br>   • **计算或判断详情 `judgment`**：`kind === "系统计算"` 时展示表达式 `expression` 与求值结果 `result` 徽章；`kind === "判断"` 时展示结论 `conclusion`、理由 `reason` 及可点击高亮原文的 `evidence[*]` 芯片；<br>   • **因果链双向跳转**：存在 `cause_problem_id` 时渲染 **`起因问题：<cause_problem_id>`** 跳转按钮；同时反向索引被本问题引出的后续问题，渲染 **`衍生问题：<child_problem_id>`** 跳转按钮（支持 `p1 ↔ p2` 双向定位）；<br>   • **处理经过 `steps[*]`**：按 `step_no` 顺序列出每一步 `action` 与 `result`。 | `GET /api/executions/runtime?execution_id=…`（或 `/start`、`/resume` `200` 响应）：<br>• `problems[*].problem_id`、`problem_no`、`kind`、`position_kind`、`position`<br>• `problems[*].candidate_sources[*]`<br>• `problems[*].found_at`（`kind`、`position`、`check_text` / `name`）<br>• `problems[*].judgment`（`kind`、`expression`、`result` / `conclusion`、`evidence[*]`、`reason`）<br>• `problems[*].cause_problem_id`<br>• `problems[*].steps[*]`（`step_no`、`action`、`result`）<br>• `problems[*].hand_to`、`outcome` |
| **B13 AI 调用记录区** | `#exec-ai-logs-box`<br>（含汇总统计栏 `#exec-ai-summary-bar`、状态筛选 `#exec-ai-status-filter`、缓存筛选 `#exec-ai-cache-filter`、调用卡片 `.exec-ai-log-card[data-ai-seq]`、详情折叠 `<details class="exec-ai-log-details"><summary data-clickable="true">查看提示词与回复全文</summary>…</details>`） | **G10** | 1. **顶部统计与双维筛选**：`#exec-ai-summary-bar` 展示五项计数（总调用 `total_calls`、命中缓存 `cache_hit_calls`、实际调模型 `model_invoked_calls`、成功 `succeeded_calls`、失败 `failed_calls`）；`#exec-ai-status-filter` 按 `全部状态` / `SUCCESS` / `FAILED` 筛选，`#exec-ai-cache-filter` 按 `全部来源` / `命中缓存` / `实际调用` 筛选；`ai_call_logs.length === 0` 时展示紧凑空态 **`尚无 AI 调用记录。`**。<br>2. **调用记录卡片 `.exec-ai-log-card[data-ai-seq]`**：按 `seq ASC` 展示 `#<seq>`、`call_kind`、`prompt_version`、`instance_key`（附 `provider_type` / `model_id`）、`cache_hit` 徽章（`true` 显示 **`命中缓存`**，`false` 显示 **`实际调用`**）、`status` 徽章（`SUCCESS` / `FAILED`）、耗时 `${duration_ms} ms`、字面时间 `created_at`、64 位十六进制 `fingerprint`，以及关联 `instance_position`（渲染为可点击定位 `B10`/`B11` 对应实例或字段行的按钮）。<br>3. **提示词与回复全文展开**：每张卡片提供 `<details class="exec-ai-log-details">`（`<summary data-clickable="true">查看提示词与回复全文</summary>`），展开展示完整 `prompt`、原始 `reply`（无则标注无回复）与 `error_message`；其中 `status === "FAILED"` 的失败记录默认置 `open` 展开显示 `error_message`、完整 `prompt` 与原始 `reply`。 | `GET /api/executions/runtime?execution_id=…`（或 `/start`、`/resume` `200` 响应）：<br>• `ai_call_summary`（`total_calls`、`cache_hit_calls`、`model_invoked_calls`、`succeeded_calls`、`failed_calls`）<br>• `ai_call_logs[*].seq`、`log_id`、`call_kind`、`prompt_version`、`instance_key`、`provider_type`、`model_id`、`cache_hit`、`fingerprint`、`instance_position`、`status`、`duration_ms`、`created_at`、`prompt`、`reply`、`error_message` |

### 2. 1-based Unicode 码点精确切分与多区间原文高亮算法

JavaScript 字符串的 `String.prototype.length` 与 `slice()` 按 UTF-16 码元（code unit）计数，遇到 `🚀`（`U+1F680`）等四字节非 BMP 字符时会占 2 个 UTF-16 码元，若直接按码元切片会导致其后所有出处高亮发生右偏错位。为严格对齐规范 `一、3` 与后端 `SrcRuntimeService` 的 **1-based 闭区间 Unicode 码点**定义，`B9`（`#exec-materials-box`）必须采用以下纯码点切分算法：

1. **拆分为真实 Unicode 码点数组**：
   - 使用 `const codePoints = Array.from(doc.content);` 将文档原文按 Unicode 码点迭代拆分为单码点字符串数组（满足 `codePoints.length === doc.char_count`，四字节字符如 `🚀` 精确占 `1` 个数组元素）。
2. **解析当前文档的待高亮闭区间集合**：
   - 遍历当前激活的素材位置列表，筛选归属当前文档 `doc.doc`（`src/dN`）的位置：
     - 整篇位置 `src/dN`（无 `/起~止`）：当 `codePoints.length > 0` 时映射为闭区间 `[1, codePoints.length]`；
     - 片段位置 `src/dN/start~end`：解析为整数闭区间 `[start, end]`（夹紧在 `[1, codePoints.length]` 有效边界内且满足 `start <= end`）。
3. **排序并仅合并重叠区间（保留相邻独立分段）**：
   - 将同文档全部闭区间按 `start ASC, end ASC` 排序；
   - 顺序扫描合并：仅当下一区间满足 **`nextStart <= curEnd`（发生实际码点重叠）** 时合并为 `[curStart, Math.max(curEnd, nextEnd)]`；相邻但不重叠的区间（如 `[1, 3]` 与 `[4, 6]`，`nextStart === curEnd + 1`）保持各自独立，以便在页面上清晰区分相邻两段不同出处。
4. **按码点切片、逐段 HTML 转义与自动滚动定位**：
   - 维护游标 `cursor = 1` 遍历合并后的非重叠闭区间列表 `[s, e]`：
     - 若 `cursor < s`，输出未高亮前缀 `esc(codePoints.slice(cursor - 1, s - 1).join(""))`；
     - 输出高亮片段 `<mark class="exec-source-mark" data-range="${s}~${e}">${esc(codePoints.slice(s - 1, e).join(""))}</mark>`；
     - 更新 `cursor = e + 1`；
   - 循环结束后若 `cursor <= codePoints.length`，输出尾部未高亮文本 `esc(codePoints.slice(cursor - 1).join(""))`（其中 `esc(val)` 复用 `web/executions.js` 既有 HTML 转义函数，杜绝素材正文含 `<`、`>`、`&`、`"` 时的注入风险）；
   - 渲染完成后自动将首个 `<mark class="exec-source-mark">` 平滑滚入可视区域（`scrollIntoView({ behavior: "instant", block: "nearest" })`）。

### 3. 五维运行态跨区块联动定位规则

1. **素材出处 → `B9` 原文高亮定位**：
   - 点击 `B10`（实例 `materials`、字段/列表项 `source.materials`）、`B11`（历史实例出处、未归属片段 `position`）或 `B12`（问题 `candidate_sources`、`judgment.evidence`）中的任意 `button.exec-pos-chip[data-material-pos]`（支持单位置或同源多位置集合），立即更新 `B9` 激活高亮位置集合、重绘对应 `.exec-material-doc-card` 的 `<mark class="exec-source-mark">` 并将首个命中 `<mark>` 滚入视口。
2. **实例位置 / 实例标识 → `B10` 实例树或 `B11` 历史实例定位**：
   - 点击下层子实例 `child_instance_id`、引用目标 `ref_target_id` / `ref_position`、推断依据 `basis_positions`、已作废实例的取代目标 `voided_by`、未归属记录的 `instance_id` / `eliminated_by_instance_id`、问题记录的 `position` 或 AI 调用记录的 `instance_position` 时：若目标属于活跃实例树，自动展开从根到目标 `.exec-inst-node` 的折叠路径（精确到字段级位置时高亮对应字段行）并滚入视口；若目标属于 `voided === true` 的历史实例，自动展开 `B11` 对应 `.exec-voided-inst-card[data-voided-instance-id]` 并滚入视口。
3. **问题标识 → `B12` 问题卡片与 `p1 ↔ p2` 因果链定位**：
   - 点击字段/列表项上的 `blocked_by_problem`（`button[data-jump-problem]`）、未归属记录的 `reported_problem_id`，或问题卡片上的 `起因问题：p1` / `衍生问题：p2` 因果链按钮时：若当前 `#exec-problem-filter` 筛选条件隐藏了目标问题，自动将 `#exec-problem-filter` 重置为 `全部问题` 后重绘 `B12`，再将目标 `.exec-problem-card[data-problem-id]` 滚入视口并附加焦点高亮样式。
