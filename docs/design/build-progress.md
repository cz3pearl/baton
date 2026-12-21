# 构建进度与交付说明设计

> 日期：2026-12-18
> 依据：用户决定 `docs/process/decisions.md` 的 `DEC-20261218-02`；实施计划（版本/文件见 `AGENTS.md` 第 5 节）第四节阶段 P、第六节验证台设计、第八节第 8 条
> 对应计划：阶段 P 的 P.1a（交付说明核对程序）、P.1b（补写交付说明）、P.2（只读接口）、P.3（页面）

---

## 一、目的、边界与用词

### 1. 目的

在管理后台看到三件事：

1. **进度**：计划的每个阶段、每一步做完没有，下一步是哪一步。
2. **交付**：做完的每一步带来了哪些功能，用人话写。
3. **试验**：每个功能能在后台逐层、逐单元地手动试，并知道看到什么才算对。

### 2. 边界

- 构建进度和验证台一样，属于执行环境，不是规范的一部分。
- **只读**：不建表、不写库、不加 Flyway 迁移；只读仓库里的文件和验证台的运行结果。
- **不读构建工具的运行文件**：不读 `~/baton-runs/`，也不读 `docs/process/pipeline-queue.json`。页面只显示已经合入 `main` 的结果，不显示“正在做哪一步、第几轮”。实时状态由自动推进框架的 `--status` 和桌面通知负责（`DEC-20261218-02`）。
- **运行用例和手动试验只在验证台**：构建进度只负责说明和跳转，不另做一套试验区。
- 本文第二、三节（交付说明的格式与核对规则、进度的推导规则）是阶段 P 各步（P.1a–P.3）的共同依据。实现中如需改动这两节，按上报流程交用户决定，不得自行改。P.2、P.3 在第四、五节补上接口字段和页面区块的精确定义。

### 3. 用词

| 词 | 含义 |
|---|---|
| 阶段 | 计划第四节的一个“阶段”小节，如“阶段 3：链接与执行计划” |
| 步骤 | 计划第四节表格中的一行，如 `3.2`；一步就是一个交付单元 |
| 交付说明 | 每一步一份的 `docs/delivery/<步骤>.json`，写明这一步交付了什么、怎么试 |
| 功能 | 交付说明里的一项，分能力、页面、接口、文档四类 |
| 试验 | 一个功能的一条试法：能力类指向一个已有用例，页面类写操作路径，接口类指向一个测试 |
| 层 | 验证台的 9 层（计划第六节第 1 小节），即代码中的 `CapabilityLayer` |

---

## 二、交付说明 `baton-delivery/1`

### 1. 位置、命名与谁来写

- 位置：`docs/delivery/<步骤编号>.json`，文件名与 `step` 字段完全一致，如 `docs/delivery/3.2.json`、`docs/delivery/2.9a.json`、`docs/delivery/P.1a.json`。
- 每个计划步骤恰好一份。UTF-8；无重复键；不超过 256 KiB。
- 0.1–3.4 已完成的步骤，由 P.1b 补写。
- 从 P.1a 起，每一步在本步的**最后一个子目标**里写自己的交付说明，随本步一起合入 `main`。自动推进框架在 `VERIFY_SUITE` 机械核对它存在，且 `format`、`step` 两项精确相符；缺了就作为失败项进入修正轮。
- 后续步骤若改变了已有功能的试法，在同一步顺带更新受影响步骤的交付说明。这里说的改变，例如能力、用例或冒烟测试方法改名，页面位置变动。第三节的核对会逼出这类遗漏。交付说明描述的是：这一步交付的功能，在当前 `main` 上怎么试。

### 2. 顶层字段

字段一律白名单：出现未列出的字段即为格式错误。

| 字段 | 必填 | 类型与约束 | 说明 |
|---|---|---|---|
| `format` | 是 | 固定为 `"baton-delivery/1"` | 格式版本 |
| `step` | 是 | 字符串，与计划第四节表格第一列完全一致 | 步骤编号 |
| `summary` | 是 | 非空字符串，不超过 100 字 | 一句话：这一步让系统多了什么 |
| `merged_into` | 否 | 字符串，另一个步骤编号 | 只用于“已并入”的步骤（如 `1.9` 并入 `1.4`）。出现时，`features` 与 `case_groups` 必须是空数组 |
| `case_groups` | 是 | 字符串数组，可为空，不重复 | 本步**实现并使之通过**的用例组，如 `["TC-LINK"]`。`x.0` 设计但尚未实现的用例组不写在这里 |
| `features` | 是 | 数组；除 `merged_into` 外至少 1 项 | 功能清单 |
| `not_included` | 是 | 字符串数组，可为空；每项不超过 100 字 | 这一步不做的事，免得被当成缺陷 |

### 3. 功能字段

| 字段 | 必填 | 类型与约束 | 说明 |
|---|---|---|---|
| `id` | 是 | `F1`、`F2`……在本说明内从 1 起连续编号 | 功能编号 |
| `kind` | 是 | `capability`、`page`、`api`、`document` 之一 | 功能类别 |
| `title` | 是 | 非空，不超过 30 字 | 功能名称 |
| `description` | 是 | 非空，不超过 300 字 | 人话说明：能做什么，用在什么地方 |
| `capabilities` | 仅 `capability` | 非空字符串数组，不重复 | 验证台能力名，如 `link.check` |
| `page` | 仅 `page` | 对象 `{"tab": …, "location": …}` | `tab` 为顶栏页签的 `data-tab` 值；`location` 为页签内位置的文字说明，不超过 60 字 |
| `endpoints` | 仅 `api` | 非空字符串数组，不重复；每项为“方法 + 空格 + 路径”，如 `"GET /api/progress"` | 本功能提供的接口 |
| `files` | 仅 `document` | 非空字符串数组，不重复；仓库相对路径，以 `/` 结尾表示目录 | 交付的文件 |
| `tryouts` | 除 `document` 外必填 | 1–5 条；`document` 不得有此字段 | 试验 |

某一类专属的字段，不得出现在其他类别的功能上。

### 4. 试验字段

| 功能类别 | 试验写法 | 约束 |
|---|---|---|
| `capability` | `{"case": 用例编号, "look_for": 看什么}` | 用例必须存在；该用例的能力属于本功能的 `capabilities`；该用例所在的用例组属于本说明的 `case_groups` |
| `page` | `{"steps": [操作…], "look_for": 看什么, "test": 冒烟测试}` | `steps` 1–8 项，每项不超过 80 字；`test` 写成 `全限定类名#方法名`，必须是带 `ui-smoke` 标签的测试方法 |
| `api` | `{"test": 测试, "look_for": 看什么}` | `test` 写成 `全限定类名#方法名`，必须存在 |

`look_for` 非空，不超过 200 字，写明看到什么才算对：关键输出、报哪条规则、报在哪个位置。

能力类试验**只指向已有用例，不另写输入和期望**。这些用例的输入和期望都审过，`mvn test` 每次都跑；交付说明新增的只有 `look_for`，由审查者核对。这样页面上写的，和自动测试测的，是同一份东西。

### 5. 示例（步骤 3.2）

```json
{
  "format": "baton-delivery/1",
  "step": "3.2",
  "summary": "给定一个已定稿的入口类型，找出它用到的全部静态类型，并检查能不能放在一起执行（L1、L2）",
  "case_groups": ["TC-LINK"],
  "features": [
    {
      "id": "F1",
      "kind": "capability",
      "title": "链接检查",
      "description": "从入口类型出发，沿字段、参数和校验里的类型字面量收集整棵依赖树；依赖都已定稿且同一类型只用一个版本，才算链接通过，否则列出链接问题，执行停在“执行未开始”。",
      "capabilities": ["link.check"],
      "tryouts": [
        {"case": "TC-LINK-002", "look_for": "linked 为 true；dependencies 共 6 个静态类型（含入口自身 portfolio@1），按类型名升序，没有 def/core 内置类型"},
        {"case": "TC-LINK-009", "look_for": "入口类型不存在：linked 为 false，结局为“执行未开始”；problems 只有一条 L1（版本不可用），交给设计"},
        {"case": "TC-LINK-018", "look_for": "两个字段分别引用 def/a/base 的 @1 和 @2：只报一条 L2（版本冲突），报在入口 def/a/pair@1，versions 为 [1, 2]"}
      ]
    }
  ],
  "not_included": ["不生成执行计划（3.3）", "不提供页面（3.4）"]
}
```

### 6. 写作要求（审查者按此核对文字）

1. 面向产品验收者，用人话，不贴代码。
2. `summary`、`description` 只写本步实际做到的，不写计划中尚未实现的部分。
3. 能力类试验尽量各挑一条：典型通过、典型报错、边界情况。
4. `look_for` 必须与所指用例的期望一致，或与页面的实际行为一致。
5. `not_included` 与计划行对应，写清容易被误以为属于本步、但实际不在本步的事。

---

## 三、核对规则与进度推导

### 1. 读取时核对（接口每次读取都做）

任何一条不通过，进度接口整体报错，列出全部问题，**不返回部分结果**。

| 编号 | 规则 |
|---|---|
| R1 | 格式：字段白名单、类型、必填、长度、条数、无重复键；文件名与 `step` 一致；`docs/delivery/` 下只有 `*.json` 文件，没有子目录。`docs/delivery/` 不存在或不是目录时，只报这一条，不再执行依赖交付说明集合的 R2–R8 |
| R2 | 步骤：`step` 在当前计划第四节表格中存在；一步至多一份；`merged_into` 指向的步骤存在、有自己的交付说明，且它自己没有 `merged_into`。计划读不出（本节第 3 小节的任一报错）时，只报一条“计划读不出”的 R2；需要计划的两项（`step` 在计划中、`merged_into` 指向的步骤在计划中）不再逐份检查，R2 的其余各项与 R1、R3–R8 照常执行 |
| R3 | 能力：能力类功能引用的能力都已在验证台注册 |
| R4 | 用例：能力类试验引用的用例存在；该用例的能力属于本功能的 `capabilities`；该用例的用例组属于本说明的 `case_groups` |
| R5 | 用例组归属：`case_groups` 中的用例组在用例目录中存在；同一用例组至多被一份交付说明认领 |
| R6 | 能力完整：验证台每个已注册能力，至少出现在一份交付说明的能力类功能中 |
| R7 | 文件：文档类功能的 `files` 都存在；以 `/` 结尾的必须是目录，否则必须是普通文件 |
| R8 | 用例组完整：用例目录中的每个用例组，要么恰好被一份交付说明的 `case_groups` 认领，要么它的用例文件出现在某个文档类功能的 `files` 中（即已由 `x.0` 设计、尚未实现） |

### 2. 测试时追加核对（`mvn test`，读真实仓库）

| 编号 | 规则 |
|---|---|
| T1 | 用真实的计划、交付说明、注册表和用例目录跑一遍 R1–R8，全部通过 |
| T2 | 页面类功能的 `page.tab`，是 `web/index.html` 顶栏中存在的 `data-tab` 值 |
| T3 | 页面类、接口类试验的 `test` 指向的方法存在；页面类的方法，自身或所在类带 `ui-smoke` 标签 |
| T4 | 接口类功能的 `endpoints`，在服务端请求映射中能精确找到（方法相同，路径模式字符串相同） |
| T5 | R1–R8、T2–T4 每一条至少有一个反例测试，证明它能抓住错误 |

分工：核对程序、T5 的反例测试和基线装置由 P.1a 完成；P.1b 补写 0.1–3.4 的交付说明，并在 `mvn test` 中加入对真实仓库的 T1–T4。补写完成之前，真实仓库的交付说明不全，T1 无法通过。

### 3. 读计划

- 计划文件：`docs/` 下唯一的 `implementation-plan-v*.md`。不唯一或找不到，即报错。
- 只读第四节（从 `## 四、` 起，到下一个 `## ` 标题为止）。
- 阶段：形如 `### 阶段 <键>：<标题>` 的小节标题。`<键>` 为 `0`–`9` 或 `P`；名称取标题中第一个“（”之前的部分，如“链接与执行计划”。
- 步骤：小节内以 `|` 开头的行，除表头行与分隔行外，都必须是 4 列的步骤行，且第一列符合 `^(?:[0-9]+|P)(?:\.[0-9]+)+[a-z]?$`。出现认不出的表格行，即报错。
- 步骤简称：取“做什么”列中第一个“：”之前的文字，前提是它在前 30 个字以内；否则取前 30 个字，并加“…”。
- 计划顺序：步骤在文件中出现的先后顺序。

### 4. 状态

| 对象 | 状态 | 推导 |
|---|---|---|
| 步骤 | 已完成 | `main` 上有它的交付说明，且没有 `merged_into` |
| 步骤 | 已并入 `x.y` | 有交付说明，且带 `merged_into` |
| 步骤 | 未开始 | 没有交付说明 |
| 阶段 | 未开始 / 进行中 / 已完成 | 按其步骤：没有一步完成（已并入算完成）/ 部分完成 / 全部完成 |
| 阶段 | 已过里程碑 | 另有 `docs/milestones/stage-<键>.md`，并显示该文件路径 |
| 全局 | 下一步 | 计划顺序中第一个“未开始”的步骤；全部完成则为空 |

### 5. 用例数

- **每一步**：它的 `case_groups` 中的全部用例。已运行、通过、失败数，取验证台内存中的最近一次运行结果，与验证台页面是同一份。服务重启后显示为未运行；每次合入后，自动推进框架都会全量运行一次。
- **每一层**：该层全部已注册能力的用例，口径与验证台的层节点相同。
- **每一步所属的层**：由它的能力类功能引用的能力推出，不另行填写；没有能力类功能的步骤，不属于任何层。

---

## 四、接口（P.2）

只读，不访问数据库。

| 接口 | 用途 |
|---|---|
| `GET /api/progress` | 总览：计划文件、下一步；各阶段的状态、里程碑记录，及其步骤列表（编号、简称、状态、一句话、所属层、功能数、用例数）；9 层汇总（能力数、用例数、来自哪些步骤） |
| `GET /api/progress/steps/{stepId}` | 步骤详情：计划行原文（做什么、验收、规范）、状态、一句话、功能清单（能力名带中文名与所属层；试验中的用例带标题与最近运行结果）、不做的事、各用例组的用例数 |
| `GET /api/progress/capabilities` | 能力索引：每个已注册能力出现在哪些步骤的哪些功能中（验证台反向标注用） |

- 读取时核对不通过：三个接口都按服务端现有的错误响应约定返回 HTTP 500，错误码为 `PROGRESS_SOURCE_INVALID`，并附全部问题（文件、规则编号、说明），不返回部分结果。
- 步骤不存在：`GET /api/progress/steps/{stepId}` 返回 404。
- 验证台扩展：`POST /api/workbench/run` 增加接受 `nodeId` 为 `group:<用例组>`，表示运行该用例组的全部用例。不存在的用例组，与不存在的节点同样报错。
- P.2 在本节补上三个接口的响应字段的精确定义。

---

## 五、页面（P.3）

### 1. 入口

- 顶栏新增一级页签“构建进度”，放在“验证台”之前：`button[data-tab="progress"]`，对应面板 `#tab-progress`。
- 地址：页面初次加载时读取一次。`#progress` 打开总览，`#progress/<步骤编号>` 直接打开该步详情。做法与“执行”页签相同。

### 2. 用户目标

| 编号 | 目标 |
|---|---|
| G1 | 看清整体进度：每个阶段做到哪里、下一步是什么、哪些阶段已过里程碑 |
| G2 | 看清每一步交付了什么：一句话、功能、不做的事、用例通过情况 |
| G3 | 逐层、逐单元地试：从功能直接进入验证台对应的能力并带入用例，或进入对应页面 |
| G4 | 从验证台反查：一个能力来自哪一步、哪个功能 |

### 3. 区块

| 区块 | 服务目标 | 内容与交互 |
|---|---|---|
| B1 总览 | G1 | 各阶段一行：名称、状态、完成步数/总步数、里程碑记录；顶部醒目显示“下一步” |
| B2 各层能力 | G1、G3 | 验证台 9 层各一行：能力数、用例通过/总数、来自哪些步骤；尚无能力的层显示“尚无能力” |
| B3 步骤列表 | G1、G2 | 展开一个阶段：编号、简称、状态、所属层、用例通过/总数；点击进入 B4 |
| B4 步骤详情 | G2 | 一句话、计划行原文、功能清单、不做的事、各用例组的通过情况；按钮“运行这一步的全部用例”：按用例组逐个调用 `group:<用例组>`，完成后刷新数字 |
| B5 功能与试验 | G3 | 每个功能列出试验，每条显示“看什么”与“去试”。能力类：显示用例编号、标题、最近运行结果；“去试”切到验证台，选中该能力，把该用例的输入带入试验区，并在用例列表中定位并高亮该用例行，不自动运行。页面类：显示操作步骤；“去试”切到对应页签。接口类：显示接口与测试名。文档类：显示文件路径 |
| B6 验证台反向标注 | G4 | 在验证台选中某个能力时，节点概览中显示“来自 x.y · Fn 功能名”（可多条），点击回到 B4。构建进度数据有误时，验证台照常工作，只在该处提示“构建进度数据有误” |
| 错误态 | — | 读取时核对不通过：整页只显示问题清单（文件、规则编号、说明），不显示任何部分数据 |

- 页面只读。唯一的写类请求，是“运行这一步的全部用例”调用的验证台运行（在沙盒中运行，不写正式库）。
- P.3 在本节补上 DOM 标识、空态与错误态的精确定义；冒烟测试按页面状态断言，不用截图。

---

## 六、P.1b 补写对照

下表依据计划第四节、用例文件的 `capability` 字段和现有冒烟测试整理，作为 P.1b 补写的起点。P.1b 须逐项与仓库现状核对，以核对规则为准；有出入的，在回报的“与提示不一致之处”中写明。

| 步骤 | 功能类别 | `case_groups` | 能力 / 页面 / 接口 / 文件 |
|---|---|---|---|
| 0.1 | 文档 | — | 规范文件、`AGENTS.md` |
| 0.2 | 文档 | — | `docs/design/language-samples-v3.md` |
| 0.3 | 文档 | — | `docs/design/exchange-format.md`、`docs/design/types/` |
| 0.4 | 文档 | — | `docs/design/db-schema.md`、`docs/design/db/` |
| 0.5.1–0.5.5 | 文档 | — | `docs/tests/README.md`、`docs/tests/coverage.md`、各自设计的用例文件、`docs/tests/tools/` 中对应的参考实现 |
| 1.1 | 能力 | `TC-NAME`、`TC-LIT` | `lex.identifier`、`lex.type`、`lex.def_position`、`lex.instance_position`、`lex.material_position`、`lex.literal` |
| 1.2 | 页面 | — | 验证台（`workbench`）；冒烟测试 `workbenchRootRegressionRunsAllCasesFromFilesWithZeroFailures`、`workbenchManualTrialDisplaysErrorListAndHighlightsTargetNodeInInputJsonTree` |
| 1.3 | 能力 | `TC-MODEL` | `model.roundtrip`、`model.catalog_lookup` |
| 1.4 | 能力 | `TC-EXPR`、`TC-TMPL`、`TC-ARG` | `syntax.expression`、`syntax.expand_shorthand`、`syntax.arg_value`、`syntax.template`、`syntax.template_display` |
| 1.5 | 能力 | `TC-S-STRUCT` | `check.design` |
| 1.6 | 能力 | `TC-S-ARG` | `check.design` |
| 1.7 | 能力 | `TC-S-EXPR` | `check.design` |
| 1.8 | 能力 | `TC-X` | `check.design` |
| 1.9 | 已并入 1.4 | — | — |
| 2.1 | 文档 | — | `V5__type_library_schema.sql`、`V6__type_library_builtin_seed.sql` |
| 2.2 | 能力 | `TC-DB` | `db.roundtrip`、`db.lookup` |
| 2.3 | 能力 | `TC-V-DRAFT` | `library.create_design`、`library.abandon_design`、`library.create_draft`、`library.save_draft`、`library.delete_draft` |
| 2.4 | 能力 | `TC-V-FINAL` | `library.finalize`、`library.deprecate`、`library.delete_version` |
| 2.5 | 能力 | `TC-V-CASCADE` | `library.finalize`、`library.preview` |
| 2.6 | 接口 | — | `/api/type-library/*` 中的查询、设计与草稿、定稿、级联预演 |
| 2.7 | 能力、接口、文档 | `TC-V-IO` | `library.export`、`library.import_preview`、`library.import`；导出、`ai-pack`、导入接口；给外部模型的说明文字 |
| 2.8 | 页面 | — | 概念定义 → 类型浏览；冒烟测试 `typeLibraryReadOnlyTabCoversAllDocumentedBlocksG1ToG5` |
| 2.9a | 页面 | — | 概念定义 → 设计与草稿；冒烟测试 `typeLibraryDesignAndDraftEditorCoversBlocksB10ToB15AndConfirmationBasis` |
| 2.9b | 页面 | — | 定稿、`ai-pack` 与导入、标为不再推荐；冒烟测试 `typeLibraryFinalizeCollaborationAndDeprecateFlow` |
| 2.10 | 页面 | — | 入口切换、旧概念只读；冒烟测试 `entrySwitchInitialHashRoutesAndLegacyWriteEndpointsReturn410WithoutMutatingConceptTables` |
| 2.11 | 页面 | — | 11 条体验修正；冒烟测试 `ux211Item01…`–`ux211Item11…` |
| 3.0 | 文档 | — | `TC-LINK-EXEC.json`、`TC-LINK.json`、`TC-PLAN.json`，`docs/tests/README.md` 第三节第 7 小节，对应的参考实现与核对工具扩展 |
| 3.1 | 能力 | `TC-LINK-EXEC` | `link.allocate_id`、`link.create_execution`、`link.get_execution`、`link.void_execution` |
| 3.2 | 能力 | `TC-LINK` | `link.check` |
| 3.3 | 能力 | `TC-PLAN` | `link.prepare_execution`、`link.get_plan` |
| 3.4 | 页面、接口 | — | “执行”页签（`executions`）、`/api/executions/*`；冒烟测试 `step34ExecutionPlanPageCoversAllGoalsBlocksBidirectionalJumpsFocusTrapAndV9` |
| P.1a | 文档 | — | 核对程序的源码与测试目录、`docs/design/build-progress.md` |
| P.1b | 文档 | — | `docs/delivery/` |

P.2、P.3 的交付说明由各自的步骤写：P.2 为接口类，P.3 为页面类。
