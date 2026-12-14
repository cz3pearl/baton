# 类型库只读页面设计

> 日期：2026-12-14
> 依据：《元逻辑》（版本见 `AGENTS.md` 第 5 节）二、5，三，四，七，附录 A；类型库接口设计 `docs/design/type-library-api.md`
> 对应计划：`docs/implementation-plan-v11.md` 第四节第 2.8 步

---

## 一、页面定位与五个目标

顶层导航新增只读标签页 **`类型库`**（面板 `#tab-type-library`，脚本 `web/type-library.js`）。本步只提供浏览、检索、影响评估、草稿静态检查查看与版本追溯，不包含任何写操作或预演操作（设计列表、草稿编辑、定稿与导入导出界面留到第 2.9 步；“概念定义”入口切换留到第 2.10 步）。

只读页面围绕以下五个目标组织区块：

| 目标编号 | 目标 | 核心回答的问题 |
|---|---|---|
| **G1** | **找到类型** | 库里有哪些内置类型、已定稿静态类型与草稿类型？按全名、名称、描述或类别怎么快速定位？每个类型当前处于什么版本、有没有进行中草稿（在哪个设计里）、最新版本是否不再推荐、是否落后？ |
| **G2** | **读懂定义** | 所选版本或草稿的定义句按字段名怎么读、原文怎么写？声明了哪些依据参数、哪些字段（数量、列表规格、类型或引用目标、传参、描述、字段校验）与哪些类型校验？ |
| **G3** | **评估影响** | 所选版本或草稿直接依赖了哪些静态类型、引用的版本是否已落后？反过来有哪些已定稿上层类型直接引用了本类型（本类型出新版本时会被级联）、有哪些进行中草稿引用了本类型（定稿时受 V3 最新版本/同设计规则约束）？ |
| **G4** | **判断草稿能否进入定稿** | 当前查看的草稿所在设计静态检查是否通过？落在本草稿上的问题有哪些（规则编号与定义位置）、同一设计内其他草稿还有多少处问题？哪些定稿期存储问题不在此列？ |
| **G5** | **追溯来历** | 某个已定稿静态类型经历过哪几个版本？每个版本何时定稿、升级原因是自身修改还是级联（由哪些下层新版本触发）、是否标为不再推荐？ |

---

## 二、区块划分、服务目标与接口字段映射

页面由两个互斥视图组成：**类型总表视图**（`#tl-list-panel`）与**单类型详情视图**（`#tl-detail-panel`），共划分 9 个具名区块（B1–B9）。页面展示的每一项数据均严格来自下表列出的接口与字段，前端不自行猜测或篡改业务语义。

### 1. 类型总表视图（`#tl-list-panel`）

| 区块 | DOM 标识 | 服务目标 | 展示内容与交互 | 数据来源（接口 → 字段） |
|---|---|---|---|---|
| **B1 类型总表与筛选栏** | `#tl-list-panel`<br>（含 `#tl-filter-category`、`#tl-filter-keyword`、`#btn-tl-filter-reset`、`#tl-list-count`、`#tl-types-tbody`） | **G1** | 1. **筛选栏**：按类别（全部类别 / 已定稿 / 只有草稿 / 内置）精确过滤；按关键词对全名、名称、描述做前端大小写不敏感子串过滤；显示当前匹配数 / 总数。<br>2. **总表列**：全名、名称（附描述摘要）、类别、最新版本（含“不再推荐”标记）、草稿（含所在设计）、落后状态。仅有 `type_def` 无版本且无草稿的空壳全名不列出。<br>3. 点击任意行打开该类型详情。 | `GET /api/type-library/types`：<br>• 全名：`types[*].identifier`<br>• 名称：`types[*].name`<br>• 描述（筛选与摘要）：`types[*].description`<br>• 类别：`types[*].category`<br>• 最新版本号：`types[*].latest_version`<br>• 草稿与所在设计：`types[*].has_draft`、`types[*].draft_design`<br>• 最新版本不再推荐：`types[*].deprecated`<br>• 是否落后：`types[*].outdated` |

### 2. 单类型详情视图（`#tl-detail-panel`）

| 区块 | DOM 标识 | 服务目标 | 展示内容与交互 | 数据来源（接口 → 字段） |
|---|---|---|---|---|
| **B2 详情顶栏与版本/草稿切换器** | `#tl-detail-header`<br>（含 `#btn-tl-back`、`#tl-detail-name`、`#tl-detail-id`、`#tl-detail-meta`、`#tl-detail-desc`、`#tl-detail-target-select`） | **G1、G2、G5** | 1. `← 返回列表` 按钮返回 B1 总表。<br>2. 展示当前所选目标的名称、类型全名、类别（内置类型另标明值类型/复合类型）、当前所选目标状态（版本号、定稿时间、升级原因与级联原因、不再推荐、落后；或草稿所在设计与预记级联原因）及类型描述。<br>3. 静态类型展示下拉切换器，可在“草稿（若有）”与各个已定稿版本（`@N`…`@1`）之间切换。 | `GET /api/type-library/types/detail`：<br>• 类型标识与类别：`identifier`、`category`、`builtin_kind`、`latest_version`<br>• 可切换目标清单：`versions[*]`、`draft.design`、`draft.cascade_causes[*]`<br>• 当前所选目标状态：`selected.kind`、`selected.version`、`selected.finalized_at`、`selected.upgrade_reason`、`selected.causes[*]`、`selected.deprecated`、`selected.outdated`、`selected.design`、`selected.cascade_causes[*]`<br>• 名称与描述：`definition.name`、`definition.description` |
| **B3 草稿静态检查结果** | `#tl-section-check`<br>（含 `#tl-check-headline`、`#tl-check-storage-note`、`#tl-check-breakdown`、`#tl-check-errors-list`） | **G4** | 仅当 `selected.kind === "草稿"` 时显示（内置类型与已定稿版本隐藏）：<br>1. 标题固定写 **`静态检查：通过`** 或 **`静态检查：有 N 处问题`**（`N = errors.length + other_draft_error_count`）。<br>2. 有问题时写明本草稿问题处数与同一设计内其他草稿的问题条数，并逐条列出落在本草稿上的规则编号与定义位置。<br>3. 无论通过与否，固定展示存储边界说明（见第三节）。 | `GET /api/type-library/types/detail`：<br>• 是否通过：`check_result.passed`<br>• 本草稿问题清单：`check_result.errors[*].rule`、`check_result.errors[*].at`<br>• 同设计其他草稿问题条数：`check_result.other_draft_error_count` |
| **B4 定义句** | `#tl-section-sentence`<br>（含 `#tl-sentence-display`、`#tl-sentence-raw`；内置值类型显示 `#tl-builtin-value-note`） | **G2** | 复合类型展示：<br>1. **按字段名显示的写法**（复用 `syntax.template_display`；若草稿定义句语法未写完或含未知槽位，展示错误码提示而不报错中断）。<br>2. **定义句原文**。<br>内置值类型（7 个）无定义句与成员表，显示说明提示并隐藏 B4–B7。 | `GET /api/type-library/types/detail`：<br>• 按字段名显示：`sentence_display`（异常时 `sentence_display_error`）<br>• 定义句原文：`definition.sentence` |
| **B5 依据参数** | `#tl-section-params`<br>（含 `#tl-params-tbody` 或空态提示） | **G2** | 复合类型展示依据参数列表：序号、名称、标识符（`$id`）、数量、参数类型（库中存在的类型可点击跳转到对应详情）；无参数时显示“无依据参数”。 | `GET /api/type-library/types/detail`：<br>• `definition.params[*].name`<br>• `definition.params[*].identifier`<br>• `definition.params[*].quantity`<br>• `definition.params[*].type`（跳转可达性结合 `dependencies[*]`） |
| **B6 字段** | `#tl-section-fields`<br>（含 `#tl-fields-tbody`） | **G2** | 按字段处理顺序（S4）展示全部字段：序号、名称、标识符、数量与列表规格（`至少 min 项`、`最多 max 项 / 不限最多`）、类型或引用目标（`引用 {x}` / `引用 {$p}` / 动态类型 `{path}` / 可点击跳转的内置或静态类型）、传参（`param = value`）、字段描述、字段校验（序号、作用对象、写法、内容）。 | `GET /api/type-library/types/detail`：<br>• `definition.fields[*].name`、`identifier`、`quantity`<br>• `definition.fields[*].list_spec.min_items`、`max_items`<br>• `definition.fields[*].type`、`ref_target`<br>• `definition.fields[*].arguments[*].param`、`value`<br>• `definition.fields[*].description`<br>• `definition.fields[*].field_checks[*].scope`、`form`、`content` |
| **B7 类型校验** | `#tl-section-type-checks`<br>（含 `#tl-type-checks-tbody` 或空态提示） | **G2** | 复合类型展示全部类型校验：序号（`类型校验1`…）、写法（自然语言 / 表达式 / 内置）、内容原文；无类型校验时显示“无类型校验”。 | `GET /api/type-library/types/detail`：<br>• `definition.type_checks[*].form`<br>• `definition.type_checks[*].content` |
| **B8 依赖与被依赖** | `#tl-section-relations`<br>（左栏 `#tl-dependencies-box`；右栏 `#tl-dependents-finalized-box`、`#tl-dependents-drafts-box`） | **G3** | 1. **直接依赖（左栏）**：列出当前所选版本或草稿在 V2 范围内引用的静态类型（不列内置类型与动态类型），按写出的样子展示，版本号低于被引用类型最新定稿版本的标为 `落后`；已存在的类型可点击跳转（带版本跳到该版本，不带版本且有草稿跳到草稿），仅登记 `type_def` 尚未建草稿的显示不可跳转标签 `尚未建草稿`。<br>2. **被依赖 · 已定稿类型（右栏上）**：最新定稿版本中 V2 记下的引用包含本类型的已定稿类型（恰好对应本类型升版时级联范围的直接一层），展示该类型、引用本类型的哪个版本、该引用是否落后，可点击跳到其最新定稿版本。<br>3. **被依赖 · 草稿（右栏下）**：各进行中设计里引用了本类型的草稿（带版本或不带版本都算，定稿时受 V3 约束），展示草稿及所在设计，可点击直接跳到该草稿详情。 | `GET /api/type-library/types/detail`：<br>• 直接依赖：`dependencies[*].target`、`identifier`、`version`、`name`、`latest_version`、`outdated`、`exists`、`has_draft`<br>• 被依赖（已定稿类型）：`dependents.finalized[*].identifier`、`name`、`latest_version`、`referenced_version`、`outdated`<br>• 被依赖（草稿）：`dependents.drafts[*].identifier`、`name`、`design` |
| **B9 版本历史** | `#tl-section-versions`<br>（含 `#tl-versions-tbody` 或空态提示） | **G5** | 静态类型显示（内置类型隐藏）：<br>• 若 `detail.versions` 为空（`"只有草稿"`），不调接口，显示“尚无已定稿版本”；<br>• 若非空（`"已定稿"`），按版本号列出全部历史版本：版本号、定稿时间（库内原值）、升级原因、级联原因（可点击跳转到对应下层版本）、不再推荐，以及切换到非当前版本的查看按钮。 | 1. `GET /api/type-library/types/detail`：`versions[*]`（判断是否有已定稿版本）<br>2. `GET /api/type-library/versions?identifier=…`：<br>• `versions[*].version`<br>• `versions[*].finalized_at`<br>• `versions[*].upgrade_reason`<br>• `versions[*].causes[*]`<br>• `versions[*].deprecated` |

---

## 三、草稿静态检查的边界说明（为什么不能只写“检查结果：通过”）

1. **B3 区块做什么**：
   服务端在只读连接上对草稿所在的进行中设计执行与定稿第 1 步完全相同的纯内存静态检查：`DraftTableOps.readDesignPackageAsCurrentVersion` + `StaticChecker.checkDesignPackage`（目录使用隐藏草稿的 `withoutDrafts`），检查范围覆盖全部 S 规则、V3 与 V6，**不开启写事务，也不执行定稿预演**。
2. **为什么固定注明“不含定稿时才会发现的存储问题（如文字超过列宽）”**：
   定稿（`POST /api/type-library/designs/finalize`）与级联预演（`POST /api/type-library/designs/preview`）在第 1 步静态检查通过之后，还要在数据库事务内执行第 3–4 步 **V2 版本锁定落库**以及第 6 步 **一律级联升级落库**。在极端边界下，草稿本身静态检查 0 报错（`check_result.passed === true`），但后续落库步骤仍可能因触发 `type-library.sql` 的 `VARCHAR` 列宽限制而报 `409 STORAGE_CONFLICT` 整体回滚。典型用例共 5 个：
   - **`TC-V-FINAL-057`**：草稿中不带版本的表达式校验原文恰好 2000 字符（静态检查通过），定稿 V2 锁定补上 `@1` 后超过 `type_check.content` 的 `VARCHAR(2000)` 上限；
   - **`TC-V-FINAL-058`**：草稿中不带版本的类型全名接近 255 字符（静态检查通过），定稿 V2 锁定补上 `@1` 后超过 `type_literal_ref.literal_text` 的 `VARCHAR(255)` 上限；
   - **`TC-V-CASCADE-028`**：本设计草稿静态检查通过，但级联自动升级上层类型把 `@9` 替换为 `@10` 后，上层校验原文超过 `VARCHAR(2000)` 上限；
   - **`TC-V-CASCADE-029`、`TC-V-CASCADE-030`**：触发设计名超过 125 字符（静态检查通过），级联中存在上层类型检查不通过需要创建级联设计 `"级联：<触发设计名>"` 时，设计名超过 `type_design.name` 的 `VARCHAR(128)` 上限（`029` 为定稿，`030` 为预演）。
3. **页面措辞规定**：
   因此页面绝不笼统写成“检查结果：通过”，而是明确写 **`静态检查：通过`** 或 **`静态检查：有 N 处问题`**，并在下方固定显示说明文字：**`不含定稿时才会发现的存储问题（如文字超过列宽）`**。真正能否完成定稿与级联落库，在 2.9 编辑页由定稿前的级联预演给出最终判定。
