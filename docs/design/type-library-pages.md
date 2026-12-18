# 类型库页面设计

> 日期：2026-12-15
> 依据：《元逻辑》（版本见 `AGENTS.md` 第 5 节）二、5，三，四，七，附录 A；交换格式 `docs/design/exchange-format.md`；类型库接口设计 `docs/design/type-library-api.md`
> 对应计划：实施计划（文件见 AGENTS.md 第 5 节）第四节第 2.8、2.9a、2.9b、2.10、2.11 步

---

## 一、只读浏览页面定位与五个目标（计划 2.8）

顶层导航 **`概念定义`**（`button[data-tab="concepts"]` → 面板 `#tab-concepts`，地址 `#concepts` 与 `#concepts/designs`，兼容原 `#type-library` 与 `#type-library/designs`；计划 2.10 入口切换与旧概念模块只读收口见第十节）下设两个二级子页签：**`类型浏览`**（`#tl-subtab-types`，脚本 `web/type-library.js`，只读浏览与版本维护）与 **`设计与草稿`**（`#tl-subtab-designs`，脚本 `web/type-library-form-model.js`、`web/type-library-designs.js`，计划 2.9a 设计管理与草稿编辑见第四至六节，计划 2.9b 定稿与外部模型协作见第七至九节）。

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
| **B1 类型总表与筛选栏** | `#tl-list-panel`<br>（含 `#tl-filter-category`、`#tl-filter-keyword`、`#btn-tl-filter-reset`、`#tl-list-count`、`#tl-types-tbody`、`.tl-row-desc`、`button[data-action="toggle-type-desc"]`） | **G1、G12** | 1. **筛选栏**：按类别（全部类别 / 已定稿 / 只有草稿 / 内置）精确过滤；按关键词对全名、名称、描述做前端大小写不敏感子串过滤；显示当前匹配数 / 总数。<br>2. **总表列**：全名、名称（附描述摘要）、类别、最新版本（含“不再推荐”标记）、草稿（含所在设计）、落后状态。仅有 `type_def` 无版本且无草稿的空壳全名不列出。<br>3. **长描述悬停与原地展开**：`.tl-row-desc` 默认单行省略截断，同时写入完整 `description` 的 `title` 悬停属性；对实际发生单行截断（`scrollWidth > clientWidth`）或已处于展开态的行，在描述旁显示标准 `<button type="button" data-action="toggle-type-desc">`（`展开全文` / `收起全文`），点击后在行内原地切换 `.tl-row-desc-expanded` 展开完整描述或收起折叠，不触发整行跳转。<br>4. 点击行内非展开按钮区域打开该类型详情。 | `GET /api/type-library/types`：<br>• 全名：`types[*].identifier`<br>• 名称：`types[*].name`<br>• 描述（筛选、摘要、`title` 悬停全文与原地展开全文）：`types[*].description`<br>• 类别：`types[*].category`<br>• 最新版本号：`types[*].latest_version`<br>• 草稿与所在设计：`types[*].has_draft`、`types[*].draft_design`<br>• 最新版本不再推荐：`types[*].deprecated`<br>• 是否落后：`types[*].outdated` |

### 2. 单类型详情视图（`#tl-detail-panel`）

| 区块 | DOM 标识 | 服务目标 | 展示内容与交互 | 数据来源（接口 → 字段） |
|---|---|---|---|---|
| **B2 详情顶栏与版本/草稿切换器** | `#tl-detail-header`、`#tl-detail-toast`<br>（含 `#btn-tl-back`、`#tl-detail-name`、`#tl-detail-id`、`#tl-detail-meta`、`#tl-detail-desc`、`#tl-detail-target-select`、`#btn-tl-jump-exec-preview`、`#btn-tl-deprecate-version`） | **G1、G2、G5、G12** | 1. `← 返回列表` 按钮返回 B1 总表。<br>2. 展示当前所选目标的名称、类型全名、类别（内置类型另标明值类型/复合类型）、当前所选目标状态（版本号、定稿时间、升级原因与级联原因、不再推荐、落后；或草稿所在设计与预记级联原因）及类型描述。<br>3. 静态类型展示下拉切换器，可在“草稿（若有）”与各个已定稿版本（`@N`…`@1`）之间切换。<br>4. 顶栏下方设 `#tl-detail-toast`（`.tl-toast-ok`），承接 B20 标为不再推荐成功后的视野内完成提示；常规进入详情、切换查看目标或返回总表时自动清空并隐藏。<br>5. 仅当 `detail.category !== "内置" && selected.kind === "已定稿"` 时显示 `#btn-tl-jump-exec-preview`（**`预览执行计划`**，含已标为不再推荐或落后状态的已定稿版本；内置类型与草稿隐藏），点击后带入 `<identifier>@<selected.version>` 切换至 `执行` 页签（`#tab-executions`，受未保存修改离开保护）并立即触发链接校验与计划预览（见 `docs/design/execution-plan-pages.md`）。 | 1. `GET /api/type-library/types/detail`：<br>• 类型标识与类别：`identifier`、`category`、`builtin_kind`、`latest_version`<br>• 可切换目标清单：`versions[*]`、`draft.design`、`draft.cascade_causes[*]`<br>• 当前所选目标状态：`selected.kind`、`selected.version`、`selected.finalized_at`、`selected.upgrade_reason`、`selected.causes[*]`、`selected.deprecated`、`selected.outdated`、`selected.design`、`selected.cascade_causes[*]`<br>• 名称与描述：`definition.name`、`definition.description`<br>2. `#tl-detail-toast` 完成提示（见 B20）：`POST /api/type-library/versions/deprecate` → `name`<br>3. `#btn-tl-jump-exec-preview` 跳转预览参数：`identifier`、`category`、`selected.kind`、`selected.version` → 交由 `#tab-executions` 调用 `POST /api/executions/preview` |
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
   因此页面绝不笼统写成“检查结果：通过”，而是明确写 **`静态检查：通过`** 或 **`静态检查：有 N 处问题`**，并在下方固定显示说明文字：**`不含定稿时才会发现的存储问题（如文字超过列宽）`**。真正能否完成定稿与级联落库，在 2.9b 编辑页由定稿前的级联预演给出最终判定。

---

## 四、设计与草稿编辑页面目标（计划 2.9a，G6–G7）

二级子页签 **`设计与草稿`**（`button[data-tl-subtab="designs"]` → 面板 `#tl-subtab-designs`）以**可信、易核验、可靠**为首要原则，围绕以下两个目标组织区块：

| 目标编号 | 目标 | 核心回答与解决的问题 |
|---|---|---|
| **G6** | **管理设计** | 库里有哪些进行中、已定稿、已放弃的设计？哪些是系统级联产生的设计（名称以 `"级联："` 开头）？每个设计里当前有几份草稿？如何新建设计，以及在看清将被一并删除的草稿清单并携带确认依据防并发变更的前提下安全放弃设计？ |
| **G7** | **编辑草稿** | 如何在进行中设计里新建草稿（全新类型，或以某个已定稿类型的最新版本为底稿）、逐项结构化修改与删除草稿？如何在保存前看清服务端规范 JSON、与已保存规范文本的逐行差异、改后结构化视图及静态检查结果？如何防止改动未核验误存、多页签/并发修改静默覆盖，并在保存后经服务端读回核实逐字无误？ |

---

## 五、设计与草稿编辑区块划分与接口字段映射（B10–B15）

编辑子页签包含两个互斥主视图：**设计列表视图**（`#tl-designs-list-panel`）与**单设计工作台视图**（`#tl-design-workspace-panel`），配新建设计、新建底稿、删除草稿影响确认、放弃设计影响确认与未保存修改离开提醒弹窗，共划分 6 个具名区块（B10–B15）：

| 区块 | DOM 标识 | 服务目标 | 展示内容与交互 | 数据来源（接口 → 字段） |
|---|---|---|---|---|
| **B10 设计列表与新建设计** | `#tl-designs-list-panel`、`#tl-designs-list-toast`、`#tl-create-design-modal`<br>（含 `#tl-design-status-filter`、`#tl-designs-count`、`#btn-tl-open-import`、`#btn-tl-open-create-design`、`#tl-designs-tbody`） | **G6、G9、G12** | 1. **状态筛选、完成提示与计数**：按全部状态 / 进行中 / 已定稿 / 已放弃筛选设计列表，展示匹配计数；顶栏下方设 `#tl-designs-list-toast`（`.tl-toast-ok`），在 B15 确认放弃设计返回列表后于视野内展示 **`已放弃设计“<design>”。`**。<br>2. **设计表格与无匹配空态**：设计名称（名称以 `"级联："` 开头时单独标出 **`级联设计`** 徽章）、设计说明、状态徽章、当前草稿数（`draft_count`）、操作按钮（进入单设计工作台；状态为 `"进行中"` 时另提供带 `data-danger` 的 `放弃设计` 按钮打开 B15 放弃确认弹窗）；无匹配设计时，`#tl-designs-tbody` 空态提示写明 **`当前没有匹配的设计，可点击右上角“+ 新建设计”创建，或点击“导入设计包”导入。`**。<br>3. **`+ 新建设计` 弹窗**：打开时自动接管键盘焦点并在弹窗内循环（短静态表单弹窗，不设固定底栏滚动壳）；填写设计名称与可选说明，调用新建设计接口；保留前缀、重名、超长等服务端报错在弹窗内原样呈现，创建成功后进入该设计工作台并在 B11 `#tl-design-ws-toast` 显示 **`已创建设计“<design.name>”。`**。 | 1. `GET /api/type-library/designs[?status=…]`：<br>• 设计名称与级联判定：`designs[*].name`（`name.startsWith("级联：")`）<br>• 设计说明：`designs[*].description`<br>• 状态：`designs[*].status`<br>• 草稿数：`designs[*].draft_count`<br>2. `POST /api/type-library/designs`：<br>• `design.name`、`design.description`、`design.status`<br>3. `#tl-designs-list-toast` 完成提示：`POST /api/type-library/designs/abandon` → `design` |
| **B11 单设计工作台与设计内草稿栏** | `#tl-design-workspace-panel`<br>（顶栏 `#tl-design-ws-header`、`#tl-design-ws-collab-actions`、工作台完成提示 `#tl-design-ws-toast`、左侧草稿栏 `#tl-design-drafts-sidebar`、`#tl-design-drafts-list`、右侧空态 `#tl-editor-empty-placeholder`） | **G6、G7、G12** | 1. **工作台顶栏与完成提示**：`← 返回设计列表` 按钮（有未保存修改时弹 B15 提醒）、设计名称（含 `级联设计` 徽章）、状态徽章、设计说明、草稿份数；当 `design.status === "进行中"` 时展示导出、`ai-pack`、导入、预演定稿、直接定稿、`+ 新建草稿` 与带 `data-danger` 的 `放弃设计` 按钮（设计说明较长时 `#tl-design-ws-collab-actions` 按钮组在 `#tl-design-ws-header` 顶栏内自然折行至第二行）；顶栏下方设 `#tl-design-ws-toast`（`.tl-toast-ok`），承接新建设计（`已创建设计“<design.name>”。`）、删除草稿（`已删除草稿“<deleted>”。`）、定稿通过（`finalized === true` 时 `已将设计“<design>”定稿。`）与确认导入（`已导入设计包“<design>”（<design_action>设计）。`）的视野内完成提示。<br>2. **设计内草稿栏与无草稿空态**：按设计内顺序（`package_seq`）列出 `design.types[*]`（全名 `identifier`、名称 `name`、若 `design.cascade_causes[identifier]` 非空则标出 `级联草稿` 及触发原因），点击任一草稿加载到右侧编辑区（有未保存修改时弹 B15 提醒）；进行中设计尚无草稿时，左侧 `#tl-design-drafts-list` 与右侧 `#tl-editor-empty-placeholder` 统一引导点击 **`顶栏“+ 新建草稿”`**（与顶栏单行或折行位置始终一致）。非进行中设计只读展示当前状态说明。 | 1. `GET /api/type-library/designs/detail?name=…`：<br>• `design.name`、`design.description`、`design.status`<br>• `design.types[*].identifier`、`design.types[*].name`<br>• `design.cascade_causes`<br>2. `#tl-design-ws-toast` 完成提示：<br>• `POST /api/type-library/designs` → `design.name`<br>• `POST /api/type-library/drafts/delete` → `deleted`<br>• `POST /api/type-library/designs/finalize` → 请求 `design`（仅 `finalized === true` 时展示）<br>• `POST /api/type-library/designs/import` → `design`、`design_action` |
| **B12 新建草稿引导（全新类型 / 基于最新定稿版本）** | `#tl-create-draft-modal`（含 `.tl-modal-sticky-shell`、`#tl-create-new-scroll-body`、`#tl-create-base-scroll-body`，以及新建态 B13/B14 与 `#tl-editor-save-toast`） | **G7、G12** | 仅在 `"进行中"` 设计内可用；`#tl-create-draft-modal` 打开时自动接管键盘焦点循环，并采用 `.tl-modal-sticky-shell` 两段式固定底栏布局（保留 `#tl-create-new-box` 与 `#tl-create-base-box` 各自独立的 `.modal-actions` 固定在底部，正文分别由 `#tl-create-new-scroll-body` 与 `#tl-create-base-scroll-body` 单层滚动，解除 `.tl-base-verify-result` 内层 `400px` 嵌套滚动上限），支持两种新建路径：<br>1. **新建全新类型**：关闭引导弹窗并初始化空白结构化表单进入 B13 逐项填写 → 点击 `核验新草稿` 在 B14 调用 `POST /drafts/verify`（`mode: "create"` 带 `entry`）展示服务端规范 JSON、全新增逐行视图、结构化视图与静态检查结果 → 点击 `确认新建草稿` 调用 `POST /drafts`（带 `entry`）落库并执行服务端读回逐字比对，成功后在 `#tl-editor-save-toast` 显示 **`已保存并经服务端读回逐字核对一致。`** 并自动滚入视野。<br>2. **以已定稿类型的最新版本为底稿**：候选下拉列出 `category === "已定稿" && !has_draft` 的静态类型（同时支持自由输入全名）→ 点击 `核验底稿` 调用 `POST /drafts/verify`（`mode: "create"` 带 `identifier`）在弹窗内展示底稿规范 JSON、结构化视图与静态检查结果 → 点击 `确认建立底稿并进入编辑` 调用 `POST /drafts`（带 `identifier`），从服务端读回核对逐字一致后在 B13 结构化表单中打开该草稿，同时在 `#tl-editor-save-toast` 显示 **`已以最新定稿版本建立底稿，并经服务端读回逐字核对一致。`** 并自动滚入视野。 | 1. 候选类型：`GET /api/type-library/types`：<br>• `types[*].identifier`、`name`、`category`、`latest_version`、`has_draft`、`deprecated`<br>2. 新建前核验：`POST /api/type-library/drafts/verify`（`mode: "create"`）：<br>• `entry`、`canonical_text`、`sentence_display` / `sentence_display_error`、`check_result`<br>3. 新建落库与读回比对：<br>• `POST /api/type-library/drafts` → `design`、`entry`<br>• `GET /api/type-library/types/detail?name=…&view=draft` → `canonical_text` |
| **B13 草稿结构化表单与旁侧只读服务端规范 JSON** | `#tl-draft-editor-main`<br>（含 `#tl-editor-save-toast`；左栏 `#tl-draft-form-pane`、`.tl-check-content-textarea`；右栏 `#tl-draft-canonical-pane`） | **G7、G12** | 1. **左栏结构化表单**（由无 DOM 耦合的 `web/type-library-form-model.js` 在条目 JSON 与表单状态之间一一对应互转，表单不做任何语义判断）：<br>• 基本信息：`identifier`（全新类型新建态可编辑，已有草稿只读）、`name`、可选 `description`、`sentence`；<br>• 依据参数列表（增删上移下移）：`identifier`、`name`、`quantity`、`type`；<br>• 字段列表（增删上移下移）：`identifier`、`name`、`quantity`、**仅 `quantity === "列表"` 时显示** `list_spec`（`min_items`、可选 `max_items`）、取值方式二选一（`自己存值 type` / `引用 ref_target`）、`arguments` 子列表（`param`、`value`）、可选 `description`、`field_checks` 子列表（`scope`、`form`、`content`；其中字段校验内容输入框 `textarea[data-fcheck-prop="content"]` 采用 `rows="3"` 与整行宽 `.tl-check-content-textarea`，完整容纳多行校验文本不被裁切）；<br>• 类型校验列表（增删上移下移）：`scope`（固定 `本身`）、`form`、`content`（类型校验内容输入框 `textarea[data-tcheck-prop="content"]` 同样采用 `rows="3"` 与整行宽 `.tl-check-content-textarea`）；<br>• 操作栏：`核验`（`#btn-tl-verify-draft`）、`重置`（`#btn-tl-reset-draft`）、已有草稿的 `删除草稿`（`#btn-tl-delete-draft`，带 `data-danger`）。<br>2. **右栏只读服务端规范 JSON（`#tl-canonical-json-pre`）**：展示服务端生成的 `canonical_text`（加载时为当前已保存规范文本；核验通过后更新为将要保存的规范文本；表单发生任何未重新核验的改动时，`#tl-canonical-status` 标明“有未核验修改”并将确认保存按钮置为 `disabled`）。 | 1. 已有草稿加载：`GET /api/type-library/types/detail?name=…&view=draft`：<br>• `definition`、`canonical_text`、`selected.design`、`selected.cascade_causes`<br>2. 核验更新：`POST /api/type-library/drafts/verify`：<br>• `canonical_text` |
| **B14 保存前核验与确认保存面板** | `#tl-draft-verify-panel`<br>（含 `#tl-verify-error-box`、`#tl-verify-diff-box`、`#tl-verify-diff-summary`、`#tl-verify-check-box`、`#tl-verify-structured-box`、`#tl-verify-canonical-box`、`.tl-verify-confirm-bar`、`#btn-tl-confirm-save-draft`、`#tl-editor-save-toast`） | **G7、G12** | 点击 `#btn-tl-verify-draft` 调用 `POST /api/type-library/drafts/verify`，返回后自动将 `#tl-draft-verify-panel` 滚入视口顶部，且底部 `.tl-verify-confirm-bar` 采用 `position: sticky; bottom: 0` 吸底固定，无需来回滚屏即可同时查看核验结果与确认保存按钮：<br>• 格式或存储层报错（`400`/`404`/`409`）时在 `#tl-verify-error-box` 展示服务端 `{error, message}`，确认保存按钮保持 `disabled`；<br>• `200` 时展示四项服务端回滚事务核验结果并启用 `#btn-tl-confirm-save-draft`（一旦表单再次改动立即重新置为 `disabled`，直至再次核验）：<br>  1) **逐行差异（`#tl-verify-diff-box`）**：由同一次 `computeLineDiff` 产出的差异行序列同源渲染顶部统计摘要 `#tl-verify-diff-summary`（固定格式 **`新增 X 行 / 删除 Y 行 / 新文本共 Z 行`**，计行规则见第十一节第 5 小节）与下方 `.tl-diff-container`（对比 `saved_canonical_text`［新建为空］与 `canonical_text`，无差异时除无变化说明外照常渲染全部 `.tl-diff-same` 行；只做展示，不做判断）；<br>  2) **改后的结构化视图（`#tl-verify-structured-box`）**：复用 2.8 的 B4（定义句按字段名显示与原文）、B5（参数）、B6（字段）、B7（类型校验）渲染；<br>  3) **静态检查结果（`#tl-verify-check-box`）**：措辞同 2.8 B3（`静态检查：通过` 或 `静态检查：有 N 处问题`，固定附注 `不含定稿时才会发现的存储问题（如文字超过列宽）`，列出本草稿 `errors` 与同设计其他草稿 `other_draft_error_count`）；<br>  4) **服务端规范 JSON（`#tl-verify-canonical-box`）**：`canonical_text`。<br>• 点击确认保存：保存已有草稿调 `PUT /drafts`（必带加载时的 `expected_text`，冲突报 `409 DRAFT_CHANGED`），新建调 `POST /drafts`；成功后立即调 `GET /types/detail?name=…&view=draft` 读回 `canonical_text` 与提交的 `canonical_text` 逐字比对，不一致立即报错；核对一致后在 `#tl-editor-save-toast` 显示 **`已保存并经服务端读回逐字核对一致。`** 并自动滚入视野。 | 1. `POST /api/type-library/drafts/verify`：<br>• `mode`、`design`、`entry`、`canonical_text`、`saved_canonical_text`<br>• `sentence_display`、`sentence_display_error`<br>• `check_result.passed`、`check_result.errors[*].rule`、`check_result.errors[*].at`、`check_result.other_draft_error_count`<br>2. `PUT /api/type-library/drafts`（必带 `expected_text`）/ `POST /api/type-library/drafts`<br>3. 保存后读回：`GET /api/type-library/types/detail?name=…&view=draft` → `canonical_text`、`selected.design` |
| **B15 影响确认与未保存离开提醒弹窗** | `#tl-delete-draft-modal`（含 `.tl-modal-sticky-shell`、`#tl-delete-draft-modal-body`）、`#tl-abandon-design-modal`（含 `.tl-modal-sticky-shell`、`#tl-abandon-design-modal-body`）、`#tl-unsaved-confirm-modal` | **G6、G7、G12** | 3 个弹窗打开时均自动接管键盘焦点并在弹窗内循环：<br>1. **删除草稿影响确认弹窗（`#tl-delete-draft-modal`）**：采用 `.tl-modal-sticky-shell` 固定底栏布局（正文置于 `#tl-delete-draft-modal-body` 独立滚动）；实时请求 `GET /types/detail?name=…&view=draft`，在弹窗内展示引用本草稿的其他进行中草稿清单（`dependents.drafts` 排除自身自指项，含 `identifier`、`name`、`design`）及当前草稿规范文本摘要；确认删除时请求 `POST /drafts/delete` **必带当时读到的 `expected_text`**（不一致由服务端报 `409 DRAFT_CHANGED` 拒绝删除），删除成功后在工作台 `#tl-design-ws-toast` 显示 **`已删除草稿“<deleted>”。`** 并滚入视野。<br>2. **放弃设计影响确认弹窗（`#tl-abandon-design-modal`）**：采用 `.tl-modal-sticky-shell` 固定底栏布局（正文置于 `#tl-abandon-design-modal-body` 独立滚动）；实时请求 `GET /designs/detail?name=…`，按设计内顺序列出将被一并删除的全部草稿（`design.types[*].identifier`、`name`）；确认放弃时请求 `POST /designs/abandon` **必带当时列出的草稿全名数组 `expected_drafts`**（不一致由服务端报 `409 DESIGN_CHANGED` 拒绝放弃），放弃成功后返回设计列表并在 `#tl-designs-list-toast` 显示 **`已放弃设计“<design>”。`**。<br>3. **未保存修改离开提醒（`#tl-unsaved-confirm-modal` + `beforeunload`）**：短确认弹窗（保持原布局，不设滚动壳）；表单存在未保存改动时，切换草稿、新建草稿、返回设计列表、切换子页签或切换顶层页签均弹出 `#tl-unsaved-confirm-modal` 二次确认；关闭或刷新浏览器标签页触发 `beforeunload` 提醒。 | 1. 删除影响与执行：<br>• `GET /api/type-library/types/detail?name=…&view=draft` → `dependents.drafts[*].identifier`、`name`、`design`，以及 `canonical_text`<br>• `POST /api/type-library/drafts/delete`（必带 `expected_text`）→ `design`、`deleted`<br>2. 放弃影响与执行：<br>• `GET /api/type-library/designs/detail?name=…` → `design.name`、`design.types[*].identifier`、`design.types[*].name`<br>• `POST /api/type-library/designs/abandon`（必带 `expected_drafts`）→ `design`、`status`、`deleted_drafts[*]` |

---

## 六、可信、易核验与防覆盖闭环说明（计划 2.9a）

1. **表单与规范 JSON 同源、先核验后保存**：
   - 结构化表单的数据转换抽离在纯数据模型 `web/type-library-form-model.js`，不耦合 DOM、不做静默 `.trim()`、不把空数字输入静默转成 `0`，所有合法性判断一律交由服务端执行。
   - 用户修改表单后，`#btn-tl-confirm-save-draft` 立即置为 `disabled`；必须先点击 `核验` 经服务端 `POST /api/type-library/drafts/verify` 在回滚事务内真实跑完落库约束与定稿第 1 步静态检查，拿到服务端产出的 `canonical_text` 后，确认保存按钮才启用，且提交的 `entry` 直接取自该次核验通过的 `canonical_text`。
2. **破坏性操作统一携带确认依据防覆盖**：
   - 保存草稿（`PUT /drafts`）携带加载基线 `expected_text`，删除草稿（`POST /drafts/delete`）携带确认弹窗加载时的 `expected_text`，放弃设计（`POST /designs/abandon`）携带确认弹窗列出的有序草稿全名清单 `expected_drafts`；服务端在 `libraryLock` 与事务内比对当前库状态，一旦期间发生外部改动立即返回 `409 DRAFT_CHANGED` 或 `409 DESIGN_CHANGED` 并整体回滚。
3. **保存后服务端独立读回逐字核对**：
   - 新建或保存接口返回 `200` 后，页面不信任本地缓存，立即发起独立的 `GET /api/type-library/types/detail?name=…&view=draft`，将服务端从数据库重新还原写出的 `canonical_text` 与提交的 `canonical_text` 做逐字符严格相等（`===`）比对；任何一处字符不符立即阻断并显式报错。

---

## 七、定稿与外部模型协作目标及分层职责原则（计划 2.9b，G8–G10）

### 1. 分层职责划分原则

- **分层职责原则**：**每一层只解决本层的问题，尽量不向外扩散。本设计定稿时，只核对本设计的概念；下层子结构在各自定义时已经核验过，不再预演；级联由上层按规则自行处理（检查不通过的进入级联设计），不属于本设计的确认范围。**
- 沿用 2.9a 的确认依据防覆盖原则：预演后确认定稿、确认导入与标为不再推荐均须在页面展示当前将生效的内容或受影响对象；其中预演后定稿与确认导入须将确认依据（`expected` / `preview`）一并回传服务端，在 `libraryLock` 与写事务内比对，不一致则整体回滚并拒绝（`409 FINALIZE_PREVIEW_STALE` / `409 IMPORT_PREVIEW_STALE`）。

### 2. 目标清单（G8–G10）

| 目标编号 | 目标 | 核心回答与解决的问题 |
|---|---|---|
| **G8** | **定稿** | 默认先执行预演，按概念看清每个概念的静态检查结果、将成为的版本号、自身展开结构、引用的外部类型（仅全名与版本，可跳转）、动态字段“运行时核验”来源及被依赖跳转后，再携带依据确认定稿；如选择不预演直接定稿，必须经过明确写明“未预演，结果以实际定稿为准”的额外确认；定稿完成后如实报告本设计各概念的新版本与级联记录。 |
| **G9** | **与外部模型协作** | 如何导出进行中设计的设计包文件（`baton-types/2`）、原样复制带上下文参考的 `ai-pack` 文本给外部模型修改，并将外部模型回复粘贴回页面（若回复中恰好有一个 ```` ```json ```` 代码块则自动提取并回显到文本框），先执行导入预览看清设计及类型变更清单（不通过时一键生成可直接贴回模型的问题清单），再携带预览结果确认导入？ |
| **G10** | **维护版本** | 如何在类型详情里把某个不再推荐使用的已定稿版本标为“不再推荐”，并在标定前看清当前哪些已定稿上层类型（精确到版本）与进行中草稿直接引用了该类型？ |

---

## 八、定稿、导入导出与不再推荐区块划分与接口字段映射（B16–B20）

| 区块 | DOM 标识 | 服务目标 | 展示内容与交互 | 数据来源（接口 → 字段） |
|---|---|---|---|---|
| **B16 预演定稿按概念审阅弹窗** | `#tl-finalize-preview-modal`（含 `.tl-modal-sticky-shell`、滚动区 `#tl-finalize-preview-body`、列表 `#tl-finalize-concepts-list`、按钮 `#btn-tl-confirm-finalize-expected`） | **G8、G12** | 从设计工作台工具栏点击 **`预演并定稿`**（`#btn-tl-preview-finalize`）打开，调用带 `include_concepts: true` 的预演接口；弹窗采用 `.tl-modal-sticky-shell` 固定底栏布局（标题固定，说明、总览、报错框与概念列表置于 `#tl-finalize-preview-body` 内独立滚动，底部 `.modal-actions` 首屏固定可见），打开时自动接管键盘焦点循环（预演未通过时自动跳过 `disabled` 的 `#btn-tl-confirm-finalize-expected`），且每次解除 `.hidden` 后立即将 `#tl-finalize-preview-body`（及 `.tl-finalize-preview-dialog`、`#tl-finalize-preview-modal`）的 `scrollTop` 重置为 `0`：<br>1. 整设计总览提示静态检查是否全部通过（仍注明 `不含定稿时才会发现的存储问题（如文字超过列宽）`）；当且仅当 `finalized === true` 且全部概念 `check_result.passed === true` 时启用 **`确认定稿`**（提交 `POST /designs/finalize` 并携带按设计内顺序构建的 `expected`；定稿返回 `finalized === true` 后展开 B18 报告，并在工作台 `#tl-design-ws-toast` 显示 **`已将设计“<design>”定稿。`** 且自动滚入视野）。<br>2. **按概念逐项卡片**（只到概念这一层，**不渲染接口返回的 `cascade` / `cascade_design`**）：<br>   (a) 全名 `identifier`、名称 `name`、将成为 `@target_version`、`静态检查：通过` / `静态检查：有 N 处问题`（及 `errors[*]`）、旁侧 **`被依赖`** 按钮（跳到 2.8 类型详情）；<br>   (b) 可折叠展开查看自身结构（复用 2.8 B4–B7 渲染 `definition`、`sentence_display`）；<br>   (c) **引用的其他类型**：仅列出 `referenced_types[*]` 的全名、版本号与跳转按钮（不展开其内部结构）；<br>   (d) **动态结构**：列出 `dynamic_fields[*]`，合法来源标为 **`运行时核验`**，写明路径与来源定义字段及其类别（`值类型定义` 或 `复合类型定义`）。 | `POST /api/type-library/designs/preview`（请求体 `{"design": …, "include_concepts": true}`）：<br>• 总结果：`finalized`、`errors[*]`<br>• 概念清单：`concepts[*].identifier`、`name`、`target_version`、`canonical_text`、`check_result.passed`、`check_result.errors[*]`、`definition`、`sentence_display`、`sentence_display_error`<br>• 引用类型：`concepts[*].referenced_types[*].target`、`identifier`、`version`、`name`、`in_design`<br>• 动态字段：`concepts[*].dynamic_fields[*].field_identifier`、`path`、`kind`、`runtime_check`、`kind_label`、`source_owner`、`source_owner_version`、`source_field`<br>确认提交：`POST /api/type-library/designs/finalize`（带 `expected`）→ `finalized`、`versions[*]`、`cascade[*]`、`cascade_design` |
| **B17 不预演直接定稿额外确认弹窗** | `#tl-direct-finalize-modal`（按钮 `#btn-tl-direct-finalize`、`#btn-tl-confirm-direct-finalize`） | **G8、G12** | 在设计工作台工具栏点击 **`直接定稿`** 时不直接发请求，先打开 `#tl-direct-finalize-modal`（自动接管键盘焦点并在弹窗内循环；固定两段提示短弹窗，不设固定底栏滚动壳），固定显示提示语 **`未预演，结果以实际定稿为准`**；仅在点击弹窗内 **`仍要直接定稿`** 后才发起不带 `expected` 的 `POST /designs/finalize`。若定稿通过（`finalized === true`），展开 B18 报告并在工作台 `#tl-design-ws-toast` 显示 **`已将设计“<design>”定稿。`** 且自动滚入视野；若静态检查不通过（`finalized === false`），库状态不变，仅在工作台报告区展示服务端报错，不显示 `.tl-toast-ok` 成功提示条。 | `POST /api/type-library/designs/finalize`（请求体仅 `{"design": …}`，不传 `expected`）→ `finalized`、`errors[*]` / `versions[*]`、`cascade[*]`、`cascade_design` |
| **B18 定稿后结果报告** | `#tl-finalize-report-panel`（左栏标题 `#tl-finalize-report-versions-title`、新版本区 `#tl-finalize-report-versions`；右栏标题 `#tl-finalize-report-cascade-title`、级联记录区 `#tl-finalize-report-cascade`） | **G8、G12** | 定稿返回 `finalized: true` 后在工作台报告面板内展示：<br>1. **本设计新定稿版本**：标题 `#tl-finalize-report-versions-title` 动态显示 **`本设计新定稿版本（共 X 项）`**（`X = versions.length`），按定稿返回列出每个 `versions[*]`（`identifier@version`、名称、跳转查看详情按钮）；<br>2. **级联记录**：标题 `#tl-finalize-report-cascade-title` 动态显示 **`级联记录（共 Y 项）`**（`Y = cascade.length`），固定附注 **`由上层按规则自行处理，仅作记录`**，如实列出 `cascade[*]` 各项（`已升级` 及新版本号 / `检查不通过` 及错误 / `已有草稿` / `等待`）以及 `cascade_design`（若非空则提供跳转按钮）。 | `POST /api/type-library/designs/finalize`：<br>• `finalized`、`versions[*]`（项数 `versions.length`；列表项 `identifier`、`version`、`name`）<br>• `cascade[*]`（项数 `cascade.length`；列表项 `identifier`、`result`、`version`、`errors[*]`）<br>• `cascade_design` |
| **B19 导出设计包、`ai-pack` 与导入协作** | `#tl-design-ws-collab-actions`、`#tl-import-design-modal`（含 `.tl-modal-sticky-shell`、`#tl-import-modal-body`）、`#ai-pack-modal`（含 `.tl-modal-sticky-shell`、`#ai-pack-modal-body`）（控件含 `#btn-tl-export-package`、`#btn-tl-copy-aipack`、`#tl-import-textarea`、`#btn-tl-import-preview`、`#tl-import-extract-notice`、`#tl-import-problem-text`、`#btn-tl-copy-import-problems`、`#tl-import-preview-changes`、`#btn-tl-confirm-import`） | **G9、G12** | 1. **导出设计包文件**：调用下载接口触发浏览器下载 `<设计名>.baton-types.json`（仅进行中且有草稿的设计可导出，报错原样显示）。<br>2. **复制 `ai-pack`**：请求 `GET /designs/ai-pack?name=…` 获取纯文本后**一字不改**写入剪贴板；不可复制环境弹出 `#ai-pack-modal`（接管键盘焦点循环并采用 `.tl-modal-sticky-shell`，说明与 `#ai-pack-modal-textarea` 在 `#ai-pack-modal-body` 内滚动，底部 `取消` 按钮固定首屏可见）供手动全选复制。<br>3. **导入（可从设计列表工具栏 `#btn-tl-open-import` 或单设计工作台进入 `#tl-import-design-modal`）**：<br>   • 弹窗打开时自动接管键盘焦点循环（未预览或预览失效导致 `#btn-tl-confirm-import` 处于 `disabled` 时排除该按钮），并采用 `.tl-modal-sticky-shell` 固定底栏布局（说明、上传栏、文本框、提取提示、错误/改动提示、预览变更表与问题清单均置于 `#tl-import-modal-body` 内独立滚动，底部 `取消 / 预览导入 / 确认导入` 固定首屏可见）。<br>   • 粘贴文本到 `#tl-import-textarea`，点击 **`预览导入`** 前执行代码块提取规则（见第九节）：恰好 1 个 ```` ```json ```` 代码块时替换为块内正文并提示 **`已从回复中提取 JSON 代码块`**，0 个或多个则原样提交文本。<br>   • 预览返回 `valid: true` 时展示变更清单（设计名及操作、`description_action`、每个类型 `identifier`、`action`、`base_version`）并启用 **`确认导入`**（调用 `POST /designs/import` 带上文本框精确文本与服务端返回的 `preview` 对象；成功后进入该设计工作台并在 `#tl-design-ws-toast` 显示 **`已导入设计包“<design>”（<design_action>设计）。`** 且自动滚入视野；因预览过期报 `409 IMPORT_PREVIEW_STALE` 时提示 **`预览已过期，请重新预览`**，保持确认导入不可用且不生成贴回模型的问题清单）。<br>   • 预览返回 `valid: false` 或 `400`/`409`（以及确认导入返回 `IMPORT_PREVIEW_STALE` 以外的错误码）时保持确认导入不可用，并生成可直接复制贴回外部模型的问题清单文本。 | 1. 导出：`GET /api/type-library/designs/export?name=…`<br>2. `ai-pack`：`GET /api/type-library/designs/ai-pack?name=…`<br>3. 导入预览：`POST /api/type-library/designs/import/preview`（`{"text": …}`）→ `valid`、`design`、`design_action`、`description`、`description_action`、`types[*]` / `errors[*]`<br>4. 导入确认：`POST /api/type-library/designs/import`（`{"text": …, "preview": …}`）→ `design`、`design_action` |
| **B20 版本标为不再推荐弹窗** | `#btn-tl-deprecate-version`、`#tl-deprecate-modal`（含 `.tl-modal-sticky-shell`、`#tl-deprecate-modal-body`、按钮 `#btn-tl-confirm-deprecate`）、`#tl-detail-toast` | **G10、G12** | 在 2.8 单类型详情视图（`B2` 顶栏操作区）中，当 `selected.kind === "已定稿"` 且 `selected.deprecated === false` 时显示带 `data-danger` 的 **`标为不再推荐`** 按钮：<br>1. 点击先拉取最新 `GET /types/detail?name=<identifier>@<version>`，打开 `#tl-deprecate-modal`（自动接管键盘焦点循环，并采用 `.tl-modal-sticky-shell` 固定底栏布局，目标提示、报错框及两张受影响列表卡片置于 `#tl-deprecate-modal-body` 内独立滚动，底部 `.modal-actions` 固定首屏可见）展示：<br>   • 标题 **`最新定稿版本引用该版本的已定稿上层类型`** 及对应列表（来自 `dependents.finalized`，只统计上层类型的最新定稿版本，按 `referenced_version === selected.version` 过滤；若存在最新版本引用该类型其他版本的已定稿上层类型，另提示 **`另有 N 个已定稿上层类型的最新版本引用该类型的其他版本`**）；<br>   • 标题 **`引用该类型（不论哪个版本）的进行中草稿`** 及其草稿清单（来自 `dependents.drafts`）。<br>2. 点击确认 **`确认标为不再推荐`** 调用 `POST /versions/deprecate`（`{"name": "<identifier>@<version>"}`），成功后关闭弹窗、刷新类型总表并重新加载该版本详情（不再推荐标记生效，按钮隐藏），同时在详情页 `#tl-detail-toast` 显示 **`已将版本 <name> 标为不再推荐。`** 并自动滚入视野。 | 1. 详情与被依赖：`GET /api/type-library/types/detail?name=…@…` → `selected.version`、`selected.deprecated`、`dependents.finalized[*].identifier`、`name`、`latest_version`、`referenced_version`、`dependents.drafts[*].identifier`、`name`、`design`<br>2. 执行标定与完成提示：`POST /api/type-library/versions/deprecate` → `name`、`deprecated` |

---

## 九、导入代码块提取与问题清单格式规范（计划 2.9b）

1. **代码块提取规则**：
   - 用户点击 **`预览导入`**（`#btn-tl-import-preview`）时，扫描 `#tl-import-textarea` 中的文本，匹配形如 ```` ```json\r?\n([\s\S]*?)``` ```` 的围栏代码块：
   - **恰好匹配 1 个**时：将 `#tl-import-textarea` 的值替换为该代码块内的正文（去掉首尾围栏行），在界面提示 **`已从回复中提取 JSON 代码块`**，随后将这段提取后的正文提交至 `POST /api/type-library/designs/import/preview`；
   - **匹配 0 个或超过 1 个**时：不改写 `#tl-import-textarea` 内容，按原样直接提交至 `POST /api/type-library/designs/import/preview`，由服务端按严格 JSON 规则报错并生成问题清单；
   - 点击 **`确认导入`**（`#btn-tl-confirm-import`）时，直接提交当前 `#tl-import-textarea` 中的内容，确保用户看到的文本框内容与预览、确认请求体一致。

2. **导入问题清单文本格式**（供复制贴回外部模型修正后重新输出完整设计包）：
   - **第 1 行固定为**：
     ```text
     导入检查发现以下问题，请修正后重新输出完整的设计包：
     ```
   - **场景 A：导入预览返回 `HTTP 200` 且 `valid === false`**：从第 2 行起逐条输出 `errors[*]`：
     ```text
     - [<rule>] 位置：<at>
     ```
   - **场景 B：导入预览返回 `HTTP 400` 或 `HTTP 409`（`{error, message}`），或导入确认返回 `IMPORT_PREVIEW_STALE` 以外的错误码**：第 2 行输出错误码与说明：
     ```text
     - [<error>] <message>
     ```
   - **例外（导入确认返回 `HTTP 409 IMPORT_PREVIEW_STALE`）**：预览过期是本地类型库状态在预览后发生了变化，并非设计包本身有问题；此时**不生成“贴回模型”的问题清单**（隐藏问题清单区域），直接提示 **`预览已过期，请重新预览`**，并保持 **`确认导入`** 不可用。

---

## 十、入口切换与旧概念模块只读收口（计划 2.10，G11、B21–B22）

### 1. 目标（G11）

| 目标编号 | 目标 | 核心回答与解决的问题 |
|---|---|---|
| **G11** | **切换入口与旧模块只读收口** | 顶栏主入口“概念定义”统一指向新类型库（兼容原 `#concepts*` 与 `#type-library*` 初次加载地址）；原概念模块退居顶栏末尾“旧概念（只读）”并换用 `#legacy-concepts*` 地址，在保留历史概念列表、详情、版本历史、拆解树与导出的同时，移除页面写操作及 AI 提示包入口，并由服务端对三个已关闭接口以 `410 Gone`（`LEGACY_CONCEPT_READ_ONLY`）直接拒绝，确保旧表数据不再被写入且不做任何数据迁移，留待计划 9.1 整体删除。 |

### 2. 区块划分、路由规则与接口映射（B21–B22）

| 区块 | DOM 标识 | 服务目标 | 展示内容、路由与交互规则 | 数据来源与服务端边界 |
|---|---|---|---|---|
| **B21 顶栏入口与地址映射** | `header .tab-nav`<br>（`button[data-tab="concepts"]` → `#tab-concepts`；`button[data-tab="executions"]` → `#tab-executions`；`button[data-tab="legacy-concepts"]` → `#tab-legacy-concepts`） | **G11** | 1. **顶栏顺序（共 6 个页签，计划 3.4 新增“执行”）**：`需求管理`（`requirements`）→ **`概念定义`**（`concepts`，打开新类型库；原独立“类型库”页签移除）→ **`执行`**（`executions`，`button[data-tab="executions"]` → `#tab-executions`，详见 `docs/design/execution-plan-pages.md`）→ `AI模型`（`ai-models`）→ `验证台`（`workbench`）→ **`旧概念（只读）`**（`legacy-concepts`，位于顶栏末尾）。<br>2. **地址只在初次加载时解析**（不监听 `hashchange`，与 2.9a 未保存修改离开保护保持解耦）：<br>   • `#concepts`、`#concepts/types` 及 `#concepts/<其他子路径>`（含历史书签 `#concepts/list`、`#concepts/tree`）→ 新类型库 `#tab-concepts` 的 `类型浏览`（`#tl-subtab-types`）；<br>   • `#concepts/designs` → 新类型库 `#tab-concepts` 的 `设计与草稿`（`#tl-subtab-designs`）；<br>   • `#type-library`、`#type-library/types`、`#type-library/<其他子路径>` → 新类型库 `#tab-concepts` 的 `类型浏览`（现有 `#type-library` 地址继续有效）；<br>   • `#type-library/designs` → 新类型库 `#tab-concepts` 的 `设计与草稿`；<br>   • `#executions`、`#executions/<子路径>` → 执行页签 `#tab-executions`；<br>   • `#legacy-concepts`、`#legacy-concepts/list`、`#legacy-concepts/<其他子路径>` → 旧概念模块 `#tab-legacy-concepts` 的 `概念列表`（`#concept-subtab-list`）；<br>   • `#legacy-concepts/tree` → 旧概念模块 `#tab-legacy-concepts` 的 `拆解树`（`#concept-subtab-tree`）。<br>3. **页内切换写回地址**：页内切换“概念定义”及其子页签时写回 `#concepts` 或 `#concepts/designs`；页内切换“执行”时写回 `#executions`；页内切换“旧概念（只读）”及其子页签时写回 `#legacy-concepts/list` 或 `#legacy-concepts/tree`。 | 新类型库全部接口保持 `/api/type-library/*` 零改动；步骤 3.4 新增 `/api/executions/*` 详见 `docs/design/execution-plan-api.md`。 |
| **B22 旧概念（只读）面板与写接口关闭** | `#tab-legacy-concepts`<br>（含顶部固定提示 `#legacy-concepts-readonly-banner`、`#concept-subtab-list`、`#concept-subtab-tree`、`#btn-concept-export-all`、`#btn-concept-export-one`） | **G11** | 1. **顶部固定只读提示**：`#tab-legacy-concepts` 顶部固定展示 `#legacy-concepts-readonly-banner`，文案为 **`旧模块只读，新定义请在“概念定义”中进行。`**，在概念列表、概念详情与拆解树切换时始终可见。<br>2. **保留的只读与导出能力**：概念列表、单概念版本详情、版本历史切换、链接上下层跳转、拆解树按根概念与版本展开，以及“导出全部”（`#btn-concept-export-all`）与详情页单个“导出”（`#btn-concept-export-one`）。<br>3. **页面入口直接移除（非隐藏）**：从 DOM 与 `web/concepts.js` 中彻底移除 `#btn-concept-import`（导入）、`#btn-concept-copy-ai-all` / `#btn-concept-copy-ai-one`（复制给 AI）、对应复制提示标签、`#concept-import-modal` 导入弹窗及其全部事件与处理函数（通用剪贴板降级弹窗 `#ai-pack-modal` 保留供新类型库 B19 使用）。<br>4. **旧数据不迁移**：不做任何 `concept_*` 到 `type_*` 的数据转换，不改动任何数据库表或 Flyway 迁移脚本。 | 1. **保留接口（`200`）**：<br>• `GET /api/concepts`<br>• `GET /api/concepts/{conceptKey}/versions`<br>• `GET /api/concepts/{conceptKey}/versions/{versionNo}`<br>• `GET /api/concepts/{conceptKey}/versions/{versionNo}/tree`<br>• `GET /api/concept-io/export[?concept=…]`<br>2. **服务端直接拒绝（`HTTP 410 Gone`）**：<br>• `GET /api/concept-io/ai-pack`<br>• `POST /api/concept-io/import/preview`<br>• `POST /api/concept-io/import`<br>不调用旧导入服务或 `buildAiPromptPack`，固定返回 `application/json;charset=UTF-8` 的 `{code: "LEGACY_CONCEPT_READ_ONLY", error: "旧概念模块已改为只读，新定义请在“概念定义”中进行", status: 410, path, requestId}`，直至计划 9.1 整体删除。 |

---

## 十一、页面交互反馈与体验约定（计划 2.11，G12）

### 1. 目标（G12）

| 目标编号 | 目标 | 核心回答与解决的问题 |
|---|---|---|
| **G12** | **操作可感知、长内容免折返、弹窗受控** | 每次写操作完成后在视野内给出明确的成功提示条；在类型总表查看长描述、在草稿核验面板查看增删行数并确认保存、在定稿报告查看新版本与级联项数时无需人工点数或来回滚屏；“概念定义”页全部弹窗接管键盘焦点循环、长内容弹窗底栏按钮固定首屏可见，空态提示与按钮真实位置一致。 |

### 2. 全部 10 项写操作的视野内完成提示映射（4 个 `.tl-toast-ok` 容器）

“概念定义”页（`#tab-concepts`）共设置 4 个 `.tl-toast-ok` 成功提示容器：`#tl-detail-toast`（B2 单类型详情顶栏下方）、`#tl-designs-list-toast`（B10 设计列表顶栏下方）、`#tl-design-ws-toast`（B11 单设计工作台顶栏下方）、`#tl-editor-save-toast`（B13/B14 草稿编辑容器顶部）。统一由 `showConceptToast(toastId, message)` 控制展示：
- **单条互斥与自动滚入视野**：每次展示目标提示条前，先将 `#tab-concepts` 内其余 `.tl-toast-ok` 清空并隐藏，确保同一时刻 `#tab-concepts` 内最多只有 1 条成功提示条可见；解除目标提示条 `.hidden` 后立即调用 `scrollIntoView({ behavior: "instant", block: "nearest" })`（配合 `.tl-toast-ok { scroll-margin-top: 16px }`），保证在长表单底部点击保存等场景下无需手动滚屏即可在视口内看到完成提示。
- **常规导航清理与定稿落库边界**：常规从类型总表进入详情、在详情内切换查看目标或从详情返回总表时自动清空并隐藏 `#tl-detail-toast`；预演后定稿与不预演直接定稿**仅在接口返回 `finalized === true`（实际完成定稿落库）时**显示定稿完成提示条，直接定稿因静态检查未通过返回 `finalized === false` 时库状态未变，仅展示报告区错误清单，不显示 `.tl-toast-ok`。

| 序号 | 写操作 | 所在区块 | 提示容器 DOM ID | 精确提示文案 | 数据来源（接口 → 字段） |
|---:|---|---|---|---|---|
| 1 | 新建设计 | B10 → B11 | `#tl-design-ws-toast` | `已创建设计“<design.name>”。` | `POST /api/type-library/designs` → `design.name` |
| 2 | 新建草稿：全新类型 | B12 / B14 | `#tl-editor-save-toast` | `已保存并经服务端读回逐字核对一致。` | `POST /api/type-library/drafts`（传 `entry`）+ `GET /api/type-library/types/detail?name=…&view=draft` → `canonical_text` 逐字核对一致 |
| 3 | 新建草稿：以最新定稿版本为底稿 | B12 → B13 | `#tl-editor-save-toast` | `已以最新定稿版本建立底稿，并经服务端读回逐字核对一致。` | `POST /api/type-library/drafts`（传 `identifier`）+ `GET /api/type-library/types/detail?name=…&view=draft` → `canonical_text` 逐字核对一致 |
| 4 | 保存草稿 | B14 | `#tl-editor-save-toast` | `已保存并经服务端读回逐字核对一致。` | `PUT /api/type-library/drafts`（传 `entry`、`expected_text`）+ `GET /api/type-library/types/detail?name=…&view=draft` → `canonical_text` 逐字核对一致 |
| 5 | 删除草稿 | B15 → B11 | `#tl-design-ws-toast` | `已删除草稿“<deleted>”。` | `POST /api/type-library/drafts/delete` → `deleted` |
| 6 | 放弃设计 | B15 → B10 | `#tl-designs-list-toast` | `已放弃设计“<design>”。` | `POST /api/type-library/designs/abandon` → `design` |
| 7 | 预演后定稿 | B16 → B11/B18 | `#tl-design-ws-toast` | `已将设计“<design>”定稿。`（仅 `finalized === true`） | `POST /api/type-library/designs/finalize`（带 `expected`，请求 `design`，响应 `finalized === true`） |
| 8 | 直接定稿 | B17 → B11/B18 | `#tl-design-ws-toast` | `已将设计“<design>”定稿。`（仅 `finalized === true`） | `POST /api/type-library/designs/finalize`（不带 `expected`，请求 `design`，响应 `finalized === true`） |
| 9 | 确认导入 | B19 → B11 | `#tl-design-ws-toast` | `已导入设计包“<design>”（<design_action>设计）。` | `POST /api/type-library/designs/import` → `design`、`design_action`（`新建` 或 `替换`） |
| 10 | 标为不再推荐 | B20 → B2 | `#tl-detail-toast` | `已将版本 <name> 标为不再推荐。` | `POST /api/type-library/versions/deprecate` → `name` |

### 3. 弹窗键盘焦点接管与循环陷阱规则（10 个白名单弹窗）

1. **显式白名单与页面边界**：
   - 仅对“概念定义”页使用的 **10 个弹窗**启用键盘焦点接管与 `Tab` 循环（`CONCEPT_MODAL_IDS`）：`#ai-pack-modal`（B19）、`#tl-create-design-modal`（B10）、`#tl-create-draft-modal`（B12）、`#tl-delete-draft-modal`（B15）、`#tl-abandon-design-modal`（B15）、`#tl-unsaved-confirm-modal`（B15）、`#tl-finalize-preview-modal`（B16）、`#tl-direct-finalize-modal`（B17）、`#tl-import-design-modal`（B19）、`#tl-deprecate-modal`（B20）。
   - 其他顶层页签的 3 个弹窗（需求管理 `#requirement-modal`、AI 模型 `#provider-modal` 与 `#instance-modal`）不在白名单内，其 DOM、样式与交互保持零改动；本步只做打开聚焦与 `Tab` / `Shift+Tab` 循环拦截，不新增 `Esc` 关闭弹窗或关闭后焦点归还。
2. **严格可聚焦元素过滤规则（`getModalTabbableElements(dialogEl)`）**：
   在弹窗 `.modal` 对话框容器内按 DOM 顺序检索 `a[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]`，显式排除以下五类不可达节点：
   - ① `el.matches(":disabled")`（覆盖导入弹窗未预览前禁用的 `#btn-tl-confirm-import`、新建草稿方式二未核验底稿前禁用的 `#btn-tl-confirm-create-base-draft`、预演检查未通过时禁用的 `#btn-tl-confirm-finalize-expected`）；
   - ② `el.tabIndex < 0`（排除 `tabindex="-1"`）；
   - ③ 自身或任一祖先带有 `.hidden` 类，或计算样式 `display === "none"` / `visibility === "hidden"`（含隐藏文件域 `#tl-import-file.hidden` 及未激活的 `#tl-create-new-box` / `#tl-create-base-box` 分支）；
   - ④ 位于未展开的 `<details>`（`!details.open`）内部，且不是该 `<details>` 自身的直接 `<summary>`（`details.querySelector(":scope > summary") !== el`）；
   - ⑤ 几何尺寸为 0（`rect.width <= 0 || rect.height <= 0`）。
3. **打开接管与 `Tab` / `Shift+Tab` 全路径闭环拦截**：
   - **打开自动聚焦**：10 个白名单弹窗的全部打开点统一调用 `openConceptModal(modalId)`，移除 `.hidden` 后立即对首个可聚焦控件 `tabbable[0]` 调用 `focus({ preventScroll: true })`（防止自动聚焦改变滚动位置；若极端情况下 `tabbable` 为空，则为 `.modal` 临时设置 `tabindex="-1"` 并聚焦对话框容器自身）。
   - **焦点落在边界、非可聚焦节点或弹窗外时的闭环拦截**：当存在可见白名单弹窗时（若极端情况下同时有多个可见白名单弹窗，取 DOM 顺序最后一个作为活动弹窗），全局 `keydown` 监听 `e.key === "Tab"`：
     - 若 `tabbable` 为空：一律 `e.preventDefault()` 并保持聚焦 `dialogEl`；
     - 若 `document.activeElement` 不属于 `dialogEl` 的后代或等于 `dialogEl` 本身（例如点击了 `.modal-backdrop` 遮罩层，或点击了弹窗内 `<h3>` 标题、说明文字等非可聚焦节点导致 `activeElement` 变为 `document.body`）：一律 `e.preventDefault()`，按 `Tab` 强制聚焦首项 `first`，按 `Shift+Tab` 强制聚焦末项 `last`；
     - 若 `document.activeElement` 位于 `dialogEl` 内部：按 `Shift+Tab` 且焦点在 `first`（或位于不在 `tabbable` 列表中且 DOM 顺序早于 `first` / 为 `first` 祖先的节点）时 `e.preventDefault()` 跳至 `last`；按 `Tab` 且焦点在 `last`（或位于不在 `tabbable` 列表中且 DOM 顺序晚于 `last` 的节点）时 `e.preventDefault()` 跳至 `first`，确保键盘焦点绝不落到遮罩背后的页面控件上。

### 4. 弹窗固定底栏与独立滚动容器约定（7 个 `.tl-modal-sticky-shell` 弹窗）

对“概念定义”页含动态增长卡片/表格或高尺寸可拉伸文本框的 **7 个弹窗**，在其 `.modal` 容器上附加 `.tl-modal-sticky-shell`（纵向弹性布局 `max-height: 88vh; overflow: hidden`），使顶部标题固定、中间 `.tl-modal-scroll-body`（共 **8 个**滚动容器）独立纵向滚动、底部 `.modal-actions` 固定在弹窗底栏且首屏可见；其余 **3 个短静态弹窗**保持原样不改：

| 弹窗 DOM ID | 所在区块 | 是否启用 `.tl-modal-sticky-shell` | `.tl-modal-scroll-body` 容器 DOM ID 与包裹范围 | 设计依据与特殊处理 |
|---|---|---|---|---|
| `#tl-finalize-preview-modal` | B16 | **是** | `#tl-finalize-preview-body`：包裹顶部分层原则说明 `<p>`、`#tl-finalize-preview-summary`、`#tl-finalize-preview-error`、`#tl-finalize-concepts-list` | 多概念卡片列表高度远超一屏，内容区独立滚动保证首屏可见底栏 `取消` / `确认定稿`，且每次打开时重置 `#tl-finalize-preview-body.scrollTop = 0` |
| `#tl-import-design-modal` | B19 | **是** | `#tl-import-modal-body`：包裹顶部说明 `<p>`、上传栏 `.concept-import-upload-bar`、`#tl-import-textarea` 所在 `.form-row`、`#tl-import-extract-notice`、`#tl-import-error`、`#tl-import-dirty-hint`、`#tl-import-preview-changes`、`#tl-import-problems-box` | 11 行输入文本框叠加预览变更表或问题清单后总高度超出一屏，固定底栏保证 `取消 / 预览导入 / 确认导入` 首屏可见 |
| `#tl-create-draft-modal` | B12 | **是（两段式）** | • 方式一 `#tl-create-new-box` 内设 `#tl-create-new-scroll-body`（包裹说明 `<p>`），保留方式一专属 `.modal-actions`<br>• 方式二 `#tl-create-base-box` 内设 `#tl-create-base-scroll-body`（包裹说明 `<p>`、候选下拉与目标全名两个 `.form-row`、`#tl-base-verify-error`、`#tl-base-verify-result`），保留方式二专属 `.modal-actions` | 完整保留两个互斥 `.tl-modal-body-section` 原有的 `.modal-actions` 与按钮 ID；通过 `.tl-modal-sticky-shell .tl-base-verify-result { max-height: none; overflow: visible; }` **解除原 `400px` 内层嵌套滚动上限**，由 `#tl-create-base-scroll-body` 单层滚动 |
| `#tl-delete-draft-modal` | B15 | **是** | `#tl-delete-draft-modal-body`：包裹目标草稿提示 `<p>`、`#tl-delete-draft-error` 及“引用本草稿的其他进行中草稿”“当前将要删除的草稿规范文本”两张 `.tl-verify-card` | 引用者列表与规范 JSON 随类型复杂度增长，固定底栏确保确认操作按钮首屏可见 |
| `#tl-abandon-design-modal` | B15 | **是** | `#tl-abandon-design-modal-body`：包裹目标设计提示 `<p>`、`#tl-abandon-design-error` 及 `#tl-abandon-drafts-box` 所在 `.tl-verify-card` | 设计内草稿数量较多时清单可超出一屏，固定底栏防止危险确认按钮掉出首屏 |
| `#tl-deprecate-modal` | B20 | **是** | `#tl-deprecate-modal-body`：包裹目标版本提示 `<p>`、`#tl-deprecate-error` 及已定稿上层类型、进行中草稿两张 `.tl-verify-card` | 上层依赖列表随类型库规模增长，固定底栏确保操作按钮始终首屏可见 |
| `#ai-pack-modal` | B19 | **是** | `#ai-pack-modal-body`：包裹降级说明 `<p>` 与 `#ai-pack-modal-textarea`（`rows="16"`）所在 `.form-row` | 含 16 行可纵向拖拽拉伸的大文本框，固定底栏防止拉高文本框或小视口下 `取消` 按钮滚出视野 |
| `#tl-create-design-modal` | B10 | **否（保持原样）** | — | 仅含设计名称单行输入框与 2 行说明框的短静态表单，无动态增长内容，底栏天然首屏可见 |
| `#tl-unsaved-confirm-modal` | B15 | **否（保持原样）** | — | 仅含 1 段固定提示文字的短确认框，无动态内容，底栏天然首屏可见 |
| `#tl-direct-finalize-modal` | B17 | **否（保持原样）** | — | 仅含 2 段固定警示文字的短确认框，无动态内容，底栏天然首屏可见 |

### 5. B14 逐行差异统计摘要与“新文本共几行”计行规则

1. **同源单次计算**：
   B14 区块 `1. 两份规范文本的逐行差异`（`#tl-verify-diff-box`）无论处于新建态还是修改态、无论新旧文本是否完全一致，均统一调用一次 `BatonTypeFormModel.computeLineDiff(isCreateMode ? "" : saved_canonical_text, canonical_text)` 生成唯一的差异行数组 `diffRows`，在 `#tl-verify-diff-box` 顶部输出 `#tl-verify-diff-summary`：
   ```text
   新增 X 行 / 删除 Y 行 / 新文本共 Z 行
   ```
   其中 `X` 为 `kind === "add"` 的行数，`Y` 为 `kind === "del"` 的行数，`Z` 为 `kind !== "del"`（即 `same` + `add`）的行数；下方 `.tl-diff-container` 由同一份 `diffRows` 渲染全部差异行（修改态无变化时在摘要下方附无变化提示并照常渲染全部 `.tl-diff-same` 行）。
2. **“新文本共几行”精确计行规则**：
   - 将 `canonical_text` 中的 `\r\n` 统一为 `\n`；
   - 若末尾以 `\n` 结尾，仅去掉末尾这一个行终止换行符（末尾单个 `\n` 不多算空行）；
   - 空字符串计为 `0` 行，非空字符串按 `\n` 切分后的段数即为“新文本共几行”（`Z`），与 `computeLineDiff` 产出的 `kind !== "del"`（`same` + `add`）总行数恒等。
