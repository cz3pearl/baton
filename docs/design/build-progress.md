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

只读，不访问数据库。三个进度接口的响应字段统一采用与第二节 `baton-delivery/1` 一致的 `snake_case`；每个声明的对象类型键集合固定，可空标量或可空对象在无值时恒输出 `null`，只有 `features[*]` 按 `kind` 区分四类固定结构，与第二节第 3 小节类别专属字段规则一致。

### 1. 接口总览与通用约定

1. **只读与零数据库依赖**：三个进度接口均为纯只读 `GET` 接口（`Content-Type: application/json`），不注入数据源、不访问数据库；每次请求实时从仓库磁盘读取计划文件、交付说明与用例组文件并执行第三节第 1 小节 R1–R8 全量核对（不做跨请求文件缓存），用例已运行/通过/失败统计与试验最近一次运行结果实时读取自验证台 `WorkbenchService` 的内存运行结果快照。
2. **统一鉴权与请求日志**：三个接口挂载在 `/api/progress` 下，自动纳入 `ApiTokenAuthFilter` 的 `/api/*` 令牌鉴权（配置 `baton.security.api-token` 时须携带 `X-Baton-Token` 或 `Authorization: Bearer <token>`，未通过返回 `HTTP 401`）与 `ApiRequestLoggingFilter` 请求追踪日志。
3. **读取时核对优先原则**：三个接口（含 `GET /api/progress/steps/{stepId}`，不论请求的 `stepId` 是否在计划中）在构造任何业务响应前均先执行 R1–R8 全量核对；一旦存在任何问题，立即整体返回 `HTTP 500` 与错误码 `PROGRESS_SOURCE_INVALID`，绝不返回任何部分进度字段。

| 接口 | 用途 | 成功状态码 | 错误状态码 |
|---|---|---:|---|
| `GET /api/progress` | 构建进度总览（支撑区块 `B1`、`B2`、`B3`） | `200` | `500 PROGRESS_SOURCE_INVALID`（R1–R8 任一失败）；`401`（鉴权未通过） |
| `GET /api/progress/steps/{stepId}` | 单个计划步骤详情（支撑区块 `B4`、`B5` 及 `#progress/<步骤编号>` 直达） | `200` | `500 PROGRESS_SOURCE_INVALID`（R1–R8 任一失败，优先于 `404`）；`404 STEP_NOT_FOUND`（R1–R8 通过且 `stepId` 不在计划第四节步骤表中）；`401` |
| `GET /api/progress/capabilities` | 已注册能力反向归属索引（支撑区块 `B6` 验证台反向标注） | `200` | `500 PROGRESS_SOURCE_INVALID`（R1–R8 任一失败）；`401` |
| `POST /api/workbench/run`（验证台扩展） | 新增支持 `nodeId` 为 `group:<用例组>`，运行该已注册用例组的全部用例（支撑区块 `B4`“运行这一步的全部用例”） | `200` | `400`（缺失或空白 `nodeId`）；`404`（空组名、不存在或未注册的用例组）；`500`（验证台用例目录/文件异常）；`401` |

### 2. 共用子结构定义

#### 1. 层信息对象 `LayerRef`

| 字段名 | JSON 类型 | 可空 / 出现规则 | 推导来源与说明 |
|---|---|---|---|
| `number` | `integer` | 必填，非空（`1`–`9`） | `CapabilityLayer.number()` |
| `key` | `string` | 必填，非空 | `CapabilityLayer.key()`（如 `"lex"`、`"link"`，对应验证台层节点 `"layer:" + key`） |
| `title` | `string` | 必填，非空 | `CapabilityLayer.title()`（层中文名，如 `"词法"`、`"链接"`） |
| `display_label` | `string` | 必填，非空 | `CapabilityLayer.displayLabel()`（层显示名，如 `"1 词法"`、`"5 链接"`） |

#### 2. 用例运行统计对象 `CaseCounts`

| 字段名 | JSON 类型 | 可空 / 出现规则 | 推导来源与说明 |
|---|---|---|---|
| `total` | `integer` | 必填，非空（`>= 0`） | 统计范围内的总用例数；无用例组、未开始、已并入或尚无注册能力的层为 `0` |
| `executed` | `integer` | 必填，非空（`>= 0`） | 统计范围内在验证台内存 `latestResults` 中已有运行记录的用例数，恒等于 `passed + failed` 且 `<= total`；服务重启或清空后为 `0` |
| `passed` | `integer` | 必填，非空（`>= 0`） | 最近一次运行 `passed == true` 的用例数 |
| `failed` | `integer` | 必填，非空（`>= 0`） | 最近一次运行 `passed == false` 的用例数 |

### 3. `GET /api/progress`（进度总览）响应字段定义

#### 1. 顶层对象

| 字段名 | JSON 类型 | 可空 / 出现规则 | 排序与推导来源 |
|---|---|---|---|
| `plan_file` | `string` | 必填，非空 | 当前计划文件的仓库相对路径，取自 `ImplementationPlan.planFile()`（即 `docs/` 下唯一匹配的 `implementation-plan-v*.md`） |
| `total_steps` | `integer` | 必填，非空（`>= 1`） | 计划第四节全部阶段的总步骤数（`ImplementationPlan.stepsInOrder().size()`） |
| `completed_steps` | `integer` | 必填，非空（`>= 0`） | 计划第四节全部阶段中已有交付说明的步骤总数（含状态为 `"已完成"` 与带 `merged_into` 的 `"已并入"` 步骤，按第三节第 4 小节计入完成） |
| `next_step` | `object \| null` | 恒出现；全部计划步骤均完成时为 `null` | 按 `ImplementationPlan.stepsInOrder()` 计划顺序找到的第一个状态为 `"未开始"`（无交付说明）的步骤，结构见下表 `NextStepSummary` |
| `stages` | `array<object>` | 必填，非空 | 按计划第四节阶段出现顺序排列的全部阶段列表，元素结构见 `StageOverview` |
| `layers` | `array<object>` | 必填，固定 `9` 项 | 固定按 `CapabilityLayer.values()` 第 `1`–`9` 层升序输出全部 `9` 层（含尚无注册能力的层），元素结构见 `LayerSummary` |

#### 2. `next_step` 对象（`NextStepSummary`）

| 字段名 | JSON 类型 | 可空 / 出现规则 | 推导来源与说明 |
|---|---|---|---|
| `step` | `string` | 必填，非空 | 步骤编号（如 `"P.2"`） |
| `stage_key` | `string` | 必填，非空 | 所属阶段键（`"0"`–`"9"` 或 `"P"`） |
| `stage_name` | `string` | 必填，非空 | 所属阶段名称（如 `"构建进度"`） |
| `short_title` | `string` | 必填，非空 | 按第三节第 3 小节规则计算的步骤简称（`PlanReader.computeShortTitle`） |
| `what_to_do` | `string` | 必填，非空 | 计划第四节表格该步“做什么”列原文 |

#### 3. `stages[*]` 阶段对象（`StageOverview`，按计划第四节阶段顺序排列）

| 字段名 | JSON 类型 | 可空 / 出现规则 | 排序与推导来源 |
|---|---|---|---|
| `key` | `string` | 必填，非空 | 阶段键（`"0"`–`"9"` 或 `"P"`） |
| `name` | `string` | 必填，非空 | 阶段名称：取 `### 阶段 <键>：<标题>` 中第一个 `（` 之前的部分（如 `"链接与执行计划"`） |
| `status` | `string` | 必填，非空 | 枚举 `"未开始"` \| `"进行中"` \| `"已完成"`：`completed_steps == 0` 为 `"未开始"`；`0 < completed_steps < total_steps` 为 `"进行中"`；`completed_steps == total_steps` 为 `"已完成"`（带 `merged_into` 的“已并入”步骤计入 `completed_steps`） |
| `completed_steps` | `integer` | 必填，非空（`>= 0`） | 本阶段已有交付说明的步骤数（供 `B1` 展示“完成步数/总步数”） |
| `total_steps` | `integer` | 必填，非空（`>= 1`） | 本阶段计划步骤总数 |
| `milestone_passed` | `boolean` | 必填，非空 | 检查父目录链 `docs/`、`docs/milestones/` 为非符号链接的真实目录，且 `docs/milestones/stage-<key>.md` 存在并为非符号链接的普通文件时为 `true`，否则为 `false` |
| `milestone_file` | `string \| null` | 恒出现；`milestone_passed == false` 时为 `null` | `milestone_passed == true` 时固定为仓库相对路径 `"docs/milestones/stage-<key>.md"` |
| `steps` | `array<object>` | 必填，非空 | 按该阶段内计划表格出现顺序排列的步骤摘要列表，元素结构见 `StepSummary` |

#### 4. `stages[*].steps[*]` 步骤摘要对象（`StepSummary`，按阶段内计划顺序排列）

| 字段名 | JSON 类型 | 可空 / 出现规则 | 排序与推导来源 |
|---|---|---|---|
| `step` | `string` | 必填，非空 | 步骤编号（如 `"1.1"`、`"1.9"`、`"0.5.1"`、`"2.9a"`、`"P.1a"`） |
| `short_title` | `string` | 必填，非空 | 按第三节第 3 小节规则计算的步骤简称 |
| `status` | `string` | 必填，非空 | 三态枚举：`"已完成"`（有交付说明且无 `merged_into`）、`"已并入"`（有交付说明且带 `merged_into`）、`"未开始"`（无交付说明） |
| `merged_into` | `string \| null` | 恒出现；非 `"已并入"` 时为 `null` | 当 `status == "已并入"` 时为并入的目标步骤编号（如 `"1.4"`，供 `B3` 展示“已并入 1.4”） |
| `summary` | `string \| null` | 恒出现；`"未开始"` 时为 `null` | 有交付说明（`"已完成"` 或 `"已并入"`）时为交付说明顶层 `summary` |
| `layers` | `array<LayerRef>` | 必填，非空（可为 `[]`） | 由该步交付说明中 `kind == "capability"` 功能引用的全部已注册能力推出所属 `CapabilityLayer`，按 `number` 升序去重排列；无能力类功能、`"已并入"` 或 `"未开始"` 时为 `[]` |
| `feature_count` | `integer` | 必填，非空（`>= 0`） | 该步交付说明 `features` 的条数；`"已并入"` 或 `"未开始"` 时为 `0` |
| `case_counts` | `CaseCounts` | 必填，非空 | 汇总该步交付说明 `case_groups` 中全部用例组的用例总数与验证台内存最近运行结果；无 `case_groups`、`"已并入"` 或 `"未开始"` 时全为 `0` |

#### 5. `layers[*]` 9 层汇总对象（`LayerSummary`，固定按第 1–9 层升序排列）

| 字段名 | JSON 类型 | 可空 / 出现规则 | 排序与推导来源 |
|---|---|---|---|
| `number` | `integer` | 必填，非空（`1`–`9`） | `CapabilityLayer.number()` |
| `key` | `string` | 必填，非空 | `CapabilityLayer.key()` |
| `title` | `string` | 必填，非空 | `CapabilityLayer.title()`（层中文名） |
| `display_label` | `string` | 必填，非空 | `CapabilityLayer.displayLabel()`（层显示名，如 `"1 词法"`） |
| `capability_count` | `integer` | 必填，非空（`>= 0`） | 该层在 `CapabilityRegistry` 中已注册的能力数（`registry.byLayer(layer).size()`；尚无能力的层为 `0`，供 `B2` 判断展示“尚无能力”） |
| `case_counts` | `CaseCounts` | 必填，非空 | 该层全部已注册能力的用例统计：遍历 `registry.registeredCaseGroups()` 各用例组中 `caseItem.capability()` 属于该层已注册能力的全部用例，口径与 `GET /api/workbench/tree` 层节点严格一致；`capability_count == 0` 的层四个数字全为 `0` |
| `steps` | `array<string>` | 必填，非空（可为 `[]`） | 能力类功能引用了该层已注册能力的步骤编号列表，按计划第四节步骤顺序去重排列；尚无能力的层为 `[]` |

### 4. `GET /api/progress/steps/{stepId}`（步骤详情）响应字段定义

#### 1. 存在性与三态边界

- 每次请求先执行 R1–R8 全量核对（未通过一律返回 `HTTP 500` + `PROGRESS_SOURCE_INVALID`）；
- R1–R8 通过后，凡 `stepId` 在当前计划第四节表格中存在——无论其状态为 `"已完成"`、`"已并入"`（如 `1.9`）还是尚无交付说明的 `"未开始"`（如 `4.0`）——均返回 `HTTP 200`；
- 仅当 R1–R8 通过且 `stepId` 不在当前计划第四节步骤表中时，返回 `HTTP 404` + `STEP_NOT_FOUND`。

#### 2. 顶层对象（`StepDetailResponse`）

| 字段名 | JSON 类型 | 可空 / 出现规则 | 排序与推导来源 |
|---|---|---|---|
| `step` | `string` | 必填，非空 | 步骤编号（与 `PlanStep.step()` 完全一致） |
| `stage_key` | `string` | 必填，非空 | 所属阶段键（`"0"`–`"9"` 或 `"P"`） |
| `stage_name` | `string` | 必填，非空 | 所属阶段名称 |
| `short_title` | `string` | 必填，非空 | 按第三节第 3 小节规则计算的步骤简称 |
| `what_to_do` | `string` | 必填，非空 | 计划第四节表格第一数据列“做什么”原文 |
| `acceptance` | `string` | 必填，非空 | 计划第四节表格第二数据列“验收”原文 |
| `spec` | `string` | 必填，非空 | 计划第四节表格第三数据列“规范”原文（如 `"五、3"` 或 `"—"`） |
| `status` | `string` | 必填，非空 | 三态枚举：`"已完成"` \| `"已并入"` \| `"未开始"` |
| `merged_into` | `string \| null` | 恒出现；非 `"已并入"` 时为 `null` | `"已并入"` 时为目标步骤编号（如 `"1.4"`） |
| `summary` | `string \| null` | 恒出现；`"未开始"` 时为 `null` | 有交付说明时为 `DeliveryNote.summary()` |
| `layers` | `array<LayerRef>` | 必填，非空（可为 `[]`） | 与总览中该步的 `layers` 完全一致，按层号 `number` 升序去重排列 |
| `features` | `array<object>` | 必填，非空（可为 `[]`） | 按交付说明 `features` 原顺序排列的功能详情列表；`"未开始"` 或 `"已并入"` 时为 `[]`，四类元素结构见下文 |
| `not_included` | `array<string>` | 必填，非空（可为 `[]`） | 有交付说明时按 `DeliveryNote.notIncluded()` 原顺序输出；`"未开始"` 时为 `[]` |
| `case_counts` | `CaseCounts` | 必填，非空 | 本步 `case_groups` 全部用例的汇总统计；无 `case_groups`、`"已并入"` 或 `"未开始"` 时全为 `0` |
| `case_groups` | `array<object>` | 必填，非空（可为 `[]`） | 按交付说明 `case_groups` 原顺序排列的各用例组明细列表；无 `case_groups`、`"已并入"` 或 `"未开始"` 时为 `[]`，元素结构见 `StepCaseGroupDetail` |

#### 3. `case_groups[*]` 用例组明细对象（`StepCaseGroupDetail`，按交付说明 `case_groups` 顺序排列）

| 字段名 | JSON 类型 | 可空 / 出现规则 | 推导来源与说明 |
|---|---|---|---|
| `group` | `string` | 必填，非空 | 用例组名（如 `"TC-LINK"`） |
| `title` | `string` | 必填，非空 | 用例组名称，取自 `CaseGroupFile.title()`（如 `"链接解析与校验"`；若文件 `title` 为空或空白则回退为 `group`） |
| `node_id` | `string` | 必填，非空 | 验证台按用例组运行的节点标识，固定为 `"group:" + group`（如 `"group:TC-LINK"`，供 `B4`“运行这一步的全部用例”直接调用 `POST /api/workbench/run`） |
| `case_counts` | `CaseCounts` | 必填，非空 | 该用例组内全部用例的总数及验证台内存最近运行统计 |

#### 4. `features[*]` 四类功能对象定义

四类功能均包含 `id`（`"F1"`、`"F2"`……）、`kind`（`"capability"` \| `"page"` \| `"api"` \| `"document"`）、`title`、`description` 四个公共字段，并按 `kind` 携带各自的专属字段（其他类别专属字段不出现）：

1. **`kind == "capability"`（能力类功能）**：
   - `capabilities`（`array<object>`，非空，按交付说明 `feature.capabilities` 原顺序排列）：
     - `name`（`string`，非空）：验证台能力名（如 `"link.check"`）；
     - `title`（`string`，非空）：已注册能力中文名 `RegisteredCapability.title()`（如 `"链接解析与 L1/L2 校验"`）；
     - `layer`（`LayerRef`，非空）：该能力所属层信息（`number`、`key`、`title`、`display_label`）。
   - `tryouts`（`array<object>`，非空，`1`–`5` 项，按交付说明 `feature.tryouts` 原顺序排列）：
     - `case`（`string`，非空）：用例编号（如 `"TC-LINK-002"`）；
     - `title`（`string`，非空）：用例一句话标题 `CaseGroupFile.CaseItem.title()`；
     - `capability`（`string`，非空）：该用例所属的能力名 `CaseGroupFile.CaseItem.capability()`（当同一功能包含多个能力如 `1.1` 的 `F1`/`F2`、`2.3` 的 `F2`、`3.1` 的 `F2` 时，供 `P.3` 的 `B5`“去试”精确选中对应能力节点并带入该用例）；
     - `look_for`（`string`，非空）：交付说明中的“看什么”原文；
     - `last_run`（`object`，非空）：来自验证台内存 `latestResults` 的最近一次运行结果：
       - `status`（`string`，非空）：三态枚举 `"未运行"`（内存中无该用例运行记录）\| `"通过"`（`passed == true`）\| `"失败"`（`passed == false`）；
       - `failure_reason`（`string | null`，恒出现）：`status == "失败"` 时为非空失败原因字符串 `CaseRunResult.failureReason()`；`"未运行"` 或 `"通过"` 时为 `null`。
2. **`kind == "page"`（页面类功能）**：
   - `page`（`object`，非空）：`{"tab": string, "location": string}`（原样保留交付说明中的顶栏 `data-tab` 值与页签内位置说明，供 `B5`“去试”切换到对应页签）；
   - `tryouts`（`array<object>`，非空，`1`–`5` 项，按原顺序排列）：每项含 `steps`（`array<string>`，操作步骤列表）、`look_for`（`string`）、`test`（`string`，冒烟测试 `全限定类名#方法名`）。
3. **`kind == "api"`（接口类功能）**：
   - `endpoints`（`array<string>`，非空，按原顺序排列）：每项为 `"<METHOD> <PATH>"`；
   - `tryouts`（`array<object>`，非空，`1`–`5` 项，按原顺序排列）：每项含 `test`（`string`，接口测试 `全限定类名#方法名`）、`look_for`（`string`）。
4. **`kind == "document"`（文档类功能）**：
   - `files`（`array<string>`，非空，按原顺序排列）：交付的仓库相对路径列表（目录以 `/` 结尾）；**不含 `tryouts` 字段**。

### 5. `GET /api/progress/capabilities`（能力索引）响应字段定义

| 字段路径 | JSON 类型 | 可空 / 出现规则 | 排序与推导来源 |
|---|---|---|---|
| `capabilities` | `array<object>` | 必填，非空 | 按 `CapabilityRegistry.all()` 注册顺序排列的全部已注册能力列表 |
| `capabilities[*].name` | `string` | 必填，非空 | 能力名 `RegisteredCapability.name()`（如 `"check.design"`） |
| `capabilities[*].title` | `string` | 必填，非空 | 能力中文名 `RegisteredCapability.title()`（如 `"设计包静态检查"`） |
| `capabilities[*].layer` | `LayerRef` | 必填，非空 | 所属层信息（`number`、`key`、`title`、`display_label`） |
| `capabilities[*].origins` | `array<object>` | 必填，非空（由 R6 保证核对通过时至少 `1` 项） | 该能力在全部有效交付说明 `kind == "capability"` 功能中的出现记录；严格按**计划第四节步骤顺序**，同一步内按交付说明 **`features` 顺序**排列（支撑 `B6` 展示“来自 x.y · Fn 功能名”并跳回 `B4`） |
| `capabilities[*].origins[*].step` | `string` | 必填，非空 | 步骤编号（如 `"1.5"`） |
| `capabilities[*].origins[*].short_title` | `string` | 必填，非空 | 步骤简称（如 `"结构规则"`） |
| `capabilities[*].origins[*].feature_id` | `string` | 必填，非空 | 功能编号（如 `"F1"`） |
| `capabilities[*].origins[*].feature_title` | `string` | 必填，非空 | 功能名称（如 `"单类型结构规则与 V3 类型解析检查"`） |

### 6. 错误响应精确定义

#### 1. 读取时核对不通过（`HTTP 500`，错误码 `PROGRESS_SOURCE_INVALID`）

当 R1–R8 任一规则不通过时，三个进度接口一律返回 `HTTP 500`，响应 JSON 对象固定仅含 `error`、`message`、`issues` 三个键，**不包含任何部分进度或步骤业务字段**：

```json
{
  "error": "PROGRESS_SOURCE_INVALID",
  "message": "构建进度与交付说明核对未通过（共 1 处问题）",
  "issues": [
    {
      "file": "docs/delivery/",
      "rule": "R6",
      "message": "已注册能力 \"link.check\" 未出现在任何交付说明的能力类功能中"
    }
  ]
}
```

| 字段路径 | JSON 类型 | 约束与排序规则 |
|---|---|---|
| `error` | `string` | 固定为 `"PROGRESS_SOURCE_INVALID"` |
| `message` | `string` | 非空中文汇总说明：`"构建进度与交付说明核对未通过（共 N 处问题）"` |
| `issues` | `array<object>` | 非空数组，按 `ProgressIssue.COMPARATOR`（先 `file` 字典序、再规则编号 `R1`–`R8` 序号、最后 `message` 字典序）排序的全部问题列表 |
| `issues[*].file` | `string` | 问题归属的仓库相对路径（目录以 `/` 结尾，如 `"docs/delivery/"`、`"docs/"`、`"server/src/test/resources/lang/"`；文件不带尾斜杠，如 `"docs/delivery/3.2.json"`） |
| `issues[*].rule` | `string` | 违反的核对规则编号（`"R1"`–`"R8"`） |
| `issues[*].message` | `string` | 具体中文问题说明 |

#### 2. 步骤不存在（`HTTP 404`，错误码 `STEP_NOT_FOUND`）

当且仅当 R1–R8 全量核对通过，且 `GET /api/progress/steps/{stepId}` 请求的 `stepId` 不在当前计划第四节步骤表中时，返回 `HTTP 404`，响应 JSON 对象固定仅含 `error`、`message` 两键，不含任何部分业务字段：

```json
{
  "error": "STEP_NOT_FOUND",
  "message": "计划步骤不存在：99.9"
}
```

### 7. 验证台 `POST /api/workbench/run` 按用例组运行扩展定义

- 请求体：`{"nodeId": "group:<用例组>"}`（`WorkbenchService.runNode` 对 `nodeId` 先执行 `trim()`；缺失或空白 `nodeId` 仍返回 `HTTP 400`）。
- 节点解析规则：
  - 当 `trimmedNodeId` 以 `"group:"` 开头时，截取其后组名 `<用例组>`，仅在 `CapabilityRegistry.registeredCaseGroups()` 已注册的用例组快照中精确查找（遵循 `DEC-20261217-01`，不在注册表中的未实现 `x.0` 用例组文件不作为可运行节点暴露）；
  - 若 `<用例组>` 为空（`"group:"`）、文件不存在或未在 `CapabilityRegistry.registeredCaseGroups()` 中注册，与不存在的能力树节点（`cap:not.exist`、`layer:not-exist`）采用完全一致的 `NoSuchElementException` → `GlobalApiExceptionHandler.handleNotFound` → `HTTP 404` 报错处理。
- 成功响应（`HTTP 200`）：运行该已注册用例组文件内的全部用例，将每条用例的最新 `CaseRunResult` 写入验证台内存 `latestResults`，并返回既有的 `WorkbenchDtos.RunNodeResponse`（字段保持验证台既有 `camelCase` 不变：`nodeId` 为 `"group:<用例组>"`，`title` 在用例组 `title` 非空白时为 `"<用例组标题> (<用例组>)"`、否则为 `"<用例组>"`，以及 `totalCases`、`passedCases`、`failedCases`、`caseIds`、`failures`、更新后的能力树 `tree`）。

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
