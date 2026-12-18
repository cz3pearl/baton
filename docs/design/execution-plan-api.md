# 链接与执行计划接口设计

> 日期：2026-12-18
> 依据：《元逻辑》（版本/文件见 `AGENTS.md` 第 5 节）一、1–3，五、1–3，五、11，五、16，七 V9；测试能力与语义 `docs/tests/README.md` 第三节第 7 小节；库表设计 `docs/design/db-schema.md`（原则 R1、R5、R7）；用户拍板决定 `docs/process/decisions.md`（`DEC-20261218-01` 的 `Q1-A`、`Q2-A`，以及 `DEC-20261216-02`、`DEC-20261217-02`）；类型库接口设计 `docs/design/type-library-api.md`；页面设计 `docs/design/execution-plan-pages.md`
> 对应计划：实施计划（版本/文件见 `AGENTS.md` 第 5 节）第四节第 3.4 步

---

## 一、运行前提与通用约定

1. **单实例部署与跨模块共用公平锁全程串行**：
   - Baton 服务以**单实例**方式部署运行。
   - 链接与执行计划服务（`ExecutionPlanService`，共 6 个 HTTP 接口：4 个只读查询与预览接口 + 2 个带确认依据的写接口）与类型库服务（`TypeLibraryService`，全部 `/api/type-library/*` 只读查询、预演核验与写接口）**共用同一把模块级公平锁单例 `TypeLibraryLock`（`new ReentrantLock(true)`）全程串行执行**。
   - **锁外前置校验与锁内完整连接生命周期**：所有接口的严格 UTF-8 解码、严格 JSON 语法与键集合核对、`GET` 查询参数及标量词法校验（环节标识 `stage`、入口类型名 `entry_type`、执行标识 `execution_id` / `superseded_by`、确认依据子对象结构与取值）均在获取 `TypeLibraryLock` 之前完成，非法输入不占用全局公平锁；进入 `TypeLibraryLock` 后才从数据源借出数据库连接（`JdbcTransactions.read` / `JdbcTransactions.write`），在锁内执行全部 SQL 查询、重算比对确认依据、分配 `run_ident`、写入或更新 `run_execution` / `run_plan`，完成事务提交或回滚并关闭归还连接之后才释放公平锁。该边界从根源上消除了并发定稿、一律级联升版或标为不再推荐与依赖树链接预览、准备执行或计划读取交错时的多语句读取撕裂隐患。
2. **分层纯净性与单一真源边界**：
   - 语言与链接内核层（`me.mzj.baton.lang.*`，含 `me.mzj.baton.lang.link.*`）保持纯 JDK 标准库、Jackson 与 JDK `javax.sql.DataSource` / `java.sql.*` 实现，**零 Spring / Spring MVC 依赖**。
   - 服务与 Web 接口层（`me.mzj.baton.execution.*`、`me.mzj.baton.web.ExecutionPlanController`）同源复用 `LinkRuntimeService`、`DependencyTreeResolver`、`ExecutionPlanBuilder`、`ExecutionPlanValidator`、`CanonicalJsonPrinter`、`TypePackageReader.parseStrictJson` 与 `TypeLibraryRequestParser.decodeStrictUtf8`，不复制核心 SQL、列宽约束分类或另写平行校验逻辑。
3. **基础路径、鉴权与请求追踪日志**：
   - 所有接口统一挂载在基础路径 `/api/executions` 下。
   - 自动接入 `/api/*` 统一令牌鉴权（`ApiTokenAuthFilter`：配置 `baton.security.api-token` 时须携带 `X-Baton-Token` 或 `Authorization: Bearer <token>`，未通过返回 `401`）与统一请求追踪日志（`ApiRequestLoggingFilter`，携带与回写 `X-Request-Id`）。
4. **路径与参数位置（含 `/` 类型名不入 URL 路径段）**：
   - 类型全名包含 `/`（如 `def/goal/goal@1`），**一律经 JSON 请求体或 `GET` 查询参数传递，绝不放进 URL 路径段**（避免容器拒绝路径段中转义后的 `%2F`）。
   - 执行列表、单条摘要详情与计划快照读取使用 `GET` 查询参数；链接/计划预览、准备执行与作废执行使用 `POST` 的 UTF-8 JSON 请求体（`Content-Type: application/json`）。
5. **严格 UTF-8 / JSON 请求解析与多余键（含 `"state"`）拦截**：
   - 全部 `POST` 请求体先经严格 UTF-8 解码（拒绝空请求体、非法 UTF-8 字节序列、UTF-8 BOM `U+FEFF`），再经严格 JSON 解析（拒绝同一对象内重复键、根元素后尾部多余内容）；顶层必须为非空 JSON 对象 `{...}`，且顶层与确认依据子对象内任一属性值均不得为 `null`、空数组 `[]` 或空对象 `{}`，违反时一律报 `400 FORMAT_STRUCTURE_INVALID`。
   - 严格按各接口白名单核对顶层键与确认依据子对象键：出现任何未声明的多余键（包括测试专用的 `"state"` 键）一律报 `400 FORMAT_KEY_UNKNOWN`；缺少任何必填键或必填子键一律报 `400 FORMAT_KEY_MISSING`。
6. **链接校验未通过返回 `HTTP 200` + `linked: false`**：
   - 只读链接与计划预览（`POST /api/executions/preview`）在 `entry_type` 词法合法但依赖树未通过 `L1` 或 `L2` 校验时，按规范 `五、11`“链接时出现的问题，执行不开始”返回 `HTTP 200` 与 `{"linked": false, "outcome": "执行未开始", "problems": [...]}`，不写库、零 `run_ident` 消耗。
   - 准备执行（`POST /api/executions/prepare`）要求调用方必带通过态预览确认依据 `expected_preview`；若预览通过后、确认保存前类型库状态发生变化导致锁内重算变为 `linked: false`，则按预览依据过期回滚并返回 `HTTP 409 PLAN_PREVIEW_STALE`（零 `run_ident` 消耗）。
7. **数据库 `DATETIME` 字面时间原样格式化**：
   - 接口返回的全部时间字段（`created_at`、`updated_at`、`ended_at`、`plan_created_at`）统一按数据库 `DATETIME` 列存储的字面时间（`LocalDateTime`）截断到秒原样格式化为 `"yyyy-MM-dd'T'HH:mm:ss"`，**不做任何时区换算**；可空列（如未结束执行的 `ended_at`）在数据库为 `NULL` 时直接省略对应 JSON 键，绝不写 `null`。
8. **确认写操作必带确认依据防并发覆盖**：
   - 凡页面上用户看清当前预览计划或执行状态后点击确认才触发的写操作，请求体必须携带确认依据快照：
     - 准备执行（`POST /api/executions/prepare`）：必填 `expected_preview: {entry_type, plan_json}`；锁与同一写事务内重算链接校验与规范计划文本，一旦链接未通过或 `plan_json` 有任一字符不一致，立即无条件回滚并报 `409 PLAN_PREVIEW_STALE`（尚未调用全局标识分配器，零 `run_ident` 消耗）；
     - 作废执行（`POST /api/executions/void`）：必填 `expected_current: {stage, entry_type, status}`；锁与同一写事务内 `FOR UPDATE` 读取目标执行当前状态逐项比对，任一项不一致立即回滚并报 `409 EXECUTION_STATE_CHANGED`。
9. **明确排除的内部原语**：
   - 依据 `DEC-20261218-01`（`Q2-A`），业务接口与页面**不暴露**步骤 `3.1` 内部无计划的空 `createExecution` 与独立全局标识分配 `allocateIds`。通过业务接口准备生成的执行记录自落库起即处于 `"已就绪"`（`PLANNED`）状态并一对一绑定 `run_plan` 快照（若库中存在底层测试预置的 `"已创建"` 态无计划执行记录，只读列表与摘要详情如实返回 `has_plan: false`，读取计划接口返回 `404 PLAN_NOT_FOUND`）。

---

## 二、报错格式与 HTTP 状态码映射

### 1. 统一两键错误响应体

所有链接与执行计划业务错误统一返回仅含 `error` 与 `message` 两个字段的 JSON 对象（`Content-Type: application/json;charset=UTF-8`）：

```json
{
  "error": "PLAN_PREVIEW_STALE",
  "message": "执行计划预览结果已过期，请重新预览后再确认保存"
}
```

### 2. 错误码与 HTTP 状态码字面映射表（全量 16 项，零 `default` 分支）

`LinkErrorCode`（14 项）与 `ExecutionPlanApiErrorCode`（2 项）的并集共 **16 项**（`400` 共 9 项、`404` 共 3 项、`409` 共 4 项），通过无 `default` 通配分支的显式映射表一一对应，且与 `docs/design/type-library-api.md` 第二节中所有同名错误码的 HTTP 状态码完全一致：

| 错误码 | 来源枚举 | HTTP 状态码 | 分类 | 触发条件说明 |
|---|---|---:|---|---|
| `FORMAT_STRUCTURE_INVALID` | `LinkErrorCode` | `400` | 格式与写法不对 | 请求体非合法 UTF-8 / 严格 JSON（空体、BOM、重复键、尾部多余内容）、顶层非对象或空对象、字段值为 `null` / `[]` / `{}`，或确认依据非对象 |
| `FORMAT_KEY_UNKNOWN` | `LinkErrorCode` | `400` | 格式与写法不对 | 请求体顶层或确认依据子对象包含未知键（含测试专用的 `"state"` 键） |
| `FORMAT_KEY_MISSING` | `LinkErrorCode` | `400` | 格式与写法不对 | 请求体顶层或确认依据子对象缺少必填键 |
| `FORMAT_VALUE_INVALID` | `LinkErrorCode` | `400` | 格式与写法不对 | 查询筛选 `status` 非法、`superseded_by` 自指自身，或确认依据子字段取值不合规范/与目标不一致 |
| `IDENTIFIER_INVALID` | `LinkErrorCode` | `400` | 格式与写法不对 | 环节标识 `stage` 非字符串或不符合规范 `一、1` 标识符词法（`^[a-z][a-z0-9_]*$`） |
| `TYPE_INVALID` | `LinkErrorCode` | `400` | 格式与写法不对 | `entry_type` 非字符串、词法不合法或为动态类型路径 `{…}` |
| `TYPE_BUILTIN` | `LinkErrorCode` | `400` | 格式与写法不对 | `entry_type` 为内置类型 `def/core/…` |
| `NOT_FINALIZED` | `LinkErrorCode` | `400` | 格式与写法不对 | `entry_type` 为不带 `@版本` 的静态类型全名 |
| `EXECUTION_ID_INVALID` | `LinkErrorCode` | `400` | 格式与写法不对 | `execution_id` 或 `superseded_by` 缺失、非字符串或不符合实例标识词法（`^[a-z][a-z0-9]*$`） |
| `VERSION_NOT_FOUND` | `LinkErrorCode` | `404` | 找不到 | 指定的已定稿版本 `def/…@版本` 在类型库中不存在 |
| `EXECUTION_NOT_FOUND` | `LinkErrorCode` | `404` | 找不到 | 指定的 `execution_id` 或 `superseded_by` 指向的执行记录不存在 |
| `PLAN_NOT_FOUND` | `LinkErrorCode` | `404` | 找不到 | 指定的执行记录存在，但 `run_plan` 中无对应的执行计划快照（如处于 `"已创建"` 态） |
| `STORAGE_CONFLICT` | `LinkErrorCode` | `409` | 与现状冲突 | 违反运行表唯一键、`CHECK` 约束或列宽上限（如 `stage` 超过 `VARCHAR(64)`，整单回滚零标识消耗） |
| `EXECUTION_ALREADY_ENDED` | `LinkErrorCode` | `409` | 与现状冲突 | 目标执行已处于 `"已结束"` 状态（完成、未完成或已作废），不能再次作废 |
| `PLAN_PREVIEW_STALE` | `ExecutionPlanApiErrorCode` | `409` | 与现状冲突 | 准备执行时，锁与写事务内重算链接未通过或规范计划文本与 `expected_preview` 不一致（整单回滚零标识消耗） |
| `EXECUTION_STATE_CHANGED` | `ExecutionPlanApiErrorCode` | `409` | 与现状冲突 | 作废执行时，库中目标执行当前实际状态/元数据与确认依据 `expected_current` 不一致（整单回滚） |

非业务异常沿用全局 HTTP 协议处理：未通过令牌鉴权返回 `401`；HTTP 方法不支持返回 `405`；请求媒体类型不是 `application/json` 返回 `415`；底层数据库连接故障等 `DbAccessException` 记录 `ERROR` 日志并返回 `500`。

---

## 三、只读查询与预览接口（4 个）

### 1. 只读链接校验与执行计划预览

- **方法与路径**：`POST /api/executions/preview`
- **对应内核能力**：`link.check`（依赖树 `V2` 解析与 `L1`、`L2` 校验）+ `ExecutionPlanBuilder.build`（`baton-plan/1` 推导）
- **锁与事务边界**：锁外完成请求体结构、键与 `entry_type` 词法校验；在 `TypeLibraryLock` 公平锁与只读连接（`JdbcTransactions.read`）内执行依赖树解析与计划推导，**不开启写事务、不修改任何库表、零 `run_ident` 消耗**。
- **请求体**（仅允许必填键 `entry_type`）：
  ```json
  {
    "entry_type": "def/goal/goal@1"
  }
  ```
- **逐层检查顺序**：
  1. **严格 UTF-8 与外层结构检查**：空体、非法 UTF-8、BOM、重复键、尾部多余 token、顶层非对象或空对象 `{}`，或 `entry_type` 值为 `null` / `[]` / `{}` → `400 FORMAT_STRUCTURE_INVALID`；
  2. **未知键检查**：含 `entry_type` 以外的任何键（含 `"state"`） → `400 FORMAT_KEY_UNKNOWN`；
  3. **必填键检查**：缺少 `entry_type` → `400 FORMAT_KEY_MISSING`；
  4. **入口类型词法与类别检查**：`entry_type` 非字符串、词法不合法或为动态类型 `{…}` → `400 TYPE_INVALID`；为内置类型 `def/core/…` → `400 TYPE_BUILTIN`；为不带 `@版本` 的静态类型全名 → `400 NOT_FINALIZED`；
  5. **锁内只读链接校验与计划推导**：调用 `LinkRuntimeService.checkLinkOnConnection(conn, targetRef)`：
     - 未通过 `L1` 或 `L2` 时直接返回 `HTTP 200`（`linked: false`）；
     - 通过时调用 `ExecutionPlanBuilder.build(checkResult)` 产出 `baton-plan/1` 计划节点，并经 `CanonicalJsonPrinter.printJsonNode(plan)` 生成 2 空格缩进、末尾单个 LF 的规范 JSON 文本 `plan_json`。
- **`200` 返回**：
  - **链接未通过态**（固定顶层键序 `["linked", "outcome", "problems"]`；`L1` 条目固定键序 `["rule", "kind", "at", "target", "hand_to", "outcome"]`，`L2` 条目固定键序 `["rule", "kind", "at", "conflict_type", "versions", "hand_to", "outcome"]`，按 `(rule, at, target 或 conflict_type)` 严格升序去重排列，与 `docs/tests/README.md` 第三节第 7 小节 `link.check` 100% 同形）：
    ```json
    {
      "linked": false,
      "outcome": "执行未开始",
      "problems": [
        {
          "rule": "L1",
          "kind": "版本不可用",
          "at": "def/goal/goal@99",
          "target": "def/goal/goal@99",
          "hand_to": "设计",
          "outcome": "执行未开始"
        }
      ]
    }
    ```
  - **链接通过态**（固定顶层键序 `["linked", "entry_type", "dependencies", "plan", "plan_json"]`；`dependencies[*]` 按不带版本的 `identifier` 字典序升序排列，每项固定键序 `["type", "identifier", "version", "name", "deprecated"]`；`plan` 遵循 `docs/tests/README.md` 第三节第 7 小节第（六）部分 `baton-plan/1` 全部 12 类对象与 10 个条件子键规范）：
    ```json
    {
      "linked": true,
      "entry_type": "def/goal/goal@1",
      "dependencies": [
        {
          "type": "def/goal/effect@1",
          "identifier": "def/goal/effect",
          "version": 1,
          "name": "效果",
          "deprecated": false
        },
        {
          "type": "def/goal/goal@1",
          "identifier": "def/goal/goal",
          "version": 1,
          "name": "目标",
          "deprecated": false
        }
      ],
      "plan": {
        "format": "baton-plan/1",
        "entry_type": "def/goal/goal@1",
        "static_types": [ ... ],
        "dynamic_slots": [ ... ],
        "type_plans": [ ... ]
      },
      "plan_json": "{\n  \"format\": \"baton-plan/1\",\n  ...\n}\n"
    }
    ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`TYPE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`NOT_FINALIZED`（`400`）。

### 2. 执行记录列表与状态筛选

- **方法与路径**：`GET /api/executions`
- **查询参数**：
  - `status`（可选）：省略或传空字符串 `""` 时返回全部执行记录；非空时必须为 `"已创建"`、`"已就绪"`、`"执行中"`、`"已结束"` 四种中文状态之一，否则在锁外直接报 `400 FORMAT_VALUE_INVALID`。
- **锁与事务边界**：在 `TypeLibraryLock` 公平锁与只读连接（`JdbcTransactions.read`）内关联读取 `run_execution`、`type_version`、`type_def`、可选 `superseded_by` 与 `run_plan` 存在性标记，按 `run_execution.id DESC`（最新创建在前）返回。
- **`200` 返回**（顶层固定单键 `["executions"]`；每个执行元数据对象固定键序为 `["execution_id", "root_instance_id", "stage", "entry_type", "entry_type_name", "status", "outcome"?, "superseded_by"?, "has_plan", "created_at", "updated_at", "ended_at"?]`）：
  ```json
  {
    "executions": [
      {
        "execution_id": "r02",
        "root_instance_id": "r02",
        "stage": "goal",
        "entry_type": "def/goal/goal@1",
        "entry_type_name": "目标",
        "status": "已就绪",
        "has_plan": true,
        "created_at": "2026-12-18T10:35:00",
        "updated_at": "2026-12-18T10:35:00"
      },
      {
        "execution_id": "r01",
        "root_instance_id": "r01",
        "stage": "goal",
        "entry_type": "def/goal/goal@1",
        "entry_type_name": "目标",
        "status": "已结束",
        "outcome": "已作废",
        "superseded_by": "r02",
        "has_plan": true,
        "created_at": "2026-12-18T10:30:00",
        "updated_at": "2026-12-18T10:36:00",
        "ended_at": "2026-12-18T10:36:00"
      }
    ]
  }
  ```
  - `root_instance_id`：恒输出且与 `execution_id` 逐字相等（规范 `一、3`、`五、2`、`db-schema.md` 原则 `R1`）；
  - `entry_type_name`：所绑定的已定稿入口版本在 `type_version.name` 中记录的中文名称；
  - `outcome` 与 `ended_at`：仅当 `status == "已结束"` 时输出，其余状态一律省略；
  - `superseded_by`：仅当 `outcome == "已作废"` 且记录了取代执行标识时输出，其余情况一律省略；
  - `has_plan`：布尔值，表示 `run_plan` 中是否存在该执行对应的计划快照行。
- **可能错误码**：`FORMAT_VALUE_INVALID`（`400`）。

### 3. 单条执行记录摘要详情

- **方法与路径**：`GET /api/executions/detail`
- **对应内核能力**：`link.get_execution`（扩展附带入口版本中文名 `entry_type_name`、`has_plan` 及时间戳）
- **查询参数**：
  - `execution_id`（必填）：执行标识（实例标识格式）。
- **逐层检查顺序**：
  1. 锁外词法检查：`execution_id` 缺失、为空字符串或不匹配 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；
  2. 锁内只读查询：`execution_id.length() > 32` 或 `run_execution` 中不存在该标识 → `404 EXECUTION_NOT_FOUND`。
- **`200` 返回**（顶层固定单键 `["execution"]`，内部字段与键序同 `GET /api/executions` 列表元素）：
  ```json
  {
    "execution": {
      "execution_id": "r02",
      "root_instance_id": "r02",
      "stage": "goal",
      "entry_type": "def/goal/goal@1",
      "entry_type_name": "目标",
      "status": "已就绪",
      "has_plan": true,
      "created_at": "2026-12-18T10:35:00",
      "updated_at": "2026-12-18T10:35:00"
    }
  }
  ```
- **可能错误码**：`EXECUTION_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）。

### 4. 读取已保存的执行计划快照（严格落实 `V9`）

- **方法与路径**：`GET /api/executions/plan`
- **对应内核能力**：`link.get_plan`
- **查询参数**：
  - `execution_id`（必填）：执行标识。
- **逐层检查顺序与锁内快照原样读取规则（`V9`、`R5`）**：
  1. 锁外词法检查：`execution_id` 缺失、为空字符串或不匹配 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；
  2. 锁内只读查询（`TypeLibraryLock` + `JdbcTransactions.read`）：
     - ① 查 `run_execution` 中是否存在该 `execution_id`（须 `length <= 32`），不存在 → `404 EXECUTION_NOT_FOUND`；
     - ② 查 `run_plan` 中是否存在 `execution_id` 对应的计划快照行，不存在（如处于 `"已创建"` 态） → `404 PLAN_NOT_FOUND`；
     - ③ **直接从 `run_plan.plan_json` 原样读取已存 JSON 文本作为 `plan_json`，经严格 JSON 解析与 `ExecutionPlanValidator.validate` 核验后作为 `plan` 返回，绝不在读取时查询 `type_param` / `type_field` / `type_check` 等定义表按当前类型库状态重算**——即使事后相关类型版本已被标为不再推荐、类型库已定稿级联升出新版本、或该执行本身已被作废（`outcome = "已作废"`），返回的 `plan` 与 `plan_json` 仍与保存那一刻逐字节一致（严格落实规范 `七 V9` 与 `docs/design/db-schema.md` 原则 `R5`）。
- **`200` 返回**（固定顶层键序 `["execution", "format_version", "plan_created_at", "plan", "plan_json"]`）：
  ```json
  {
    "execution": {
      "execution_id": "r01",
      "root_instance_id": "r01",
      "stage": "goal",
      "entry_type": "def/goal/goal@1",
      "entry_type_name": "目标",
      "status": "已结束",
      "outcome": "已作废",
      "superseded_by": "r02",
      "has_plan": true,
      "created_at": "2026-12-18T10:30:00",
      "updated_at": "2026-12-18T10:36:00",
      "ended_at": "2026-12-18T10:36:00"
    },
    "format_version": "baton-plan/1",
    "plan_created_at": "2026-12-18T10:30:00",
    "plan": {
      "format": "baton-plan/1",
      "entry_type": "def/goal/goal@1",
      "static_types": [ ... ],
      "dynamic_slots": [ ... ],
      "type_plans": [ ... ]
    },
    "plan_json": "{\n  \"format\": \"baton-plan/1\",\n  ...\n}\n"
  }
  ```
- **可能错误码**：`EXECUTION_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）。

---

## 四、准备执行与作废执行写接口（2 个）

### 1. 带预览确认依据生成并保存执行计划（准备执行）

- **方法与路径**：`POST /api/executions/prepare`
- **对应内核能力**：`link.prepare_execution`（附加接口层必填确认依据 `expected_preview`）
- **请求体**（仅允许且必填三个顶层键：`stage`、`entry_type`、`expected_preview`；`expected_preview` 仅允许且必填两个子键：`entry_type`、`plan_json`）：
  ```json
  {
    "stage": "goal",
    "entry_type": "def/goal/goal@1",
    "expected_preview": {
      "entry_type": "def/goal/goal@1",
      "plan_json": "{\n  \"format\": \"baton-plan/1\",\n  ...\n}\n"
    }
  }
  ```
- **逐层检查顺序、锁与写事务原子性规则**：
  1. **第 1 层：严格 UTF-8 与外层结构、键检查（锁外）**：
     - 空体、非法 UTF-8、BOM、重复键、尾部多余 token、顶层非对象或空对象 `{}`，或任意顶层属性值（`stage`、`entry_type`、`expected_preview`）为 `null`、`[]`、`{}`，或 `expected_preview` 不是 JSON 对象 → `400 FORMAT_STRUCTURE_INVALID`；
     - 顶层含 `stage`、`entry_type`、`expected_preview` 以外的任何键（含 `"state"`） → `400 FORMAT_KEY_UNKNOWN`；
     - 顶层缺少 `stage`、`entry_type`、`expected_preview` 任一键 → `400 FORMAT_KEY_MISSING`。
  2. **第 2 层：参数词法与 `expected_preview` 子对象检查（锁外，按固定先后）**：
     - ① 先查 `stage`：非字符串或不匹配规范 `一、1` 标识符规则 `^[a-z][a-z0-9_]*$` → `400 IDENTIFIER_INVALID`；
     - ② 再查 `entry_type`：非字符串、词法非法或动态类型 `{…}` → `400 TYPE_INVALID`；内置类型 `def/core/…` → `400 TYPE_BUILTIN`；不带 `@版本` 的静态类型 → `400 NOT_FINALIZED`；
     - ③ 再查 `expected_preview` 子对象：任意子键值为 `null`、`[]`、`{}` → `400 FORMAT_STRUCTURE_INVALID`；含 `entry_type`、`plan_json` 以外的未知子键 → `400 FORMAT_KEY_UNKNOWN`；缺少 `entry_type` 或 `plan_json` → `400 FORMAT_KEY_MISSING`；`expected_preview.entry_type` 不是字符串或与请求顶层 `entry_type` 不逐字相等，或 `expected_preview.plan_json` 不是非空白字符串 → `400 FORMAT_VALUE_INVALID`。
  3. **第 3 层：共享公平锁与同一写事务（`TypeLibraryLock` + `JdbcTransactions.write`）内重算比对与原子落库**：
     - ① 在同一写事务连接上运行 `LinkRuntimeService.checkLinkOnConnection(conn, targetRef)`；
     - ② 若 `!checkResult.linked()`（例如预览后版本损坏或冲突），立即抛 **`409 PLAN_PREVIEW_STALE`** 无条件回滚事务（尚未调用 `RunIdentAllocator`，零 `run_ident` 消耗）；
     - ③ 若链接通过，推导 `actualPlan = ExecutionPlanBuilder.build(checkResult)` 与 `actualPlanJson = CanonicalJsonPrinter.printJsonNode(actualPlan)`；若 `!actualPlanJson.equals(expectedPreview.planJson())`（例如预览后、确认前依赖树中某版本被标为不再推荐导致 `static_types[*].deprecated` 改变，或请求携带了过期/被篡改的 `plan_json`），立即抛 **`409 PLAN_PREVIEW_STALE`** 无条件回滚事务（零 `run_ident` 消耗）；
     - ④ 比对完全一致后，在同一写事务连接上原子执行：
       - 分配执行标识 `execId` 并写入 `run_ident`（`allocated_for = 'EXECUTION'`，同时作为根实例标识）；
       - 插入 `run_execution`（`ident = execId`, `stage_ident = stage`, `entry_version_id`, `status = 'PLANNED'`；若 `stage.length() > 64` 违反 `VARCHAR(64)` 列宽上限，捕获并映射为 **`409 STORAGE_CONFLICT`** 整单回滚，`run_ident` 随同一事务回滚且下一次分配基于 `COALESCE(MAX(seq), 0) + 1` 严格零消耗）；
       - 插入 `run_plan`（`execution_id`, `format_version = 'baton-plan/1'`, `plan_json = actualPlanJson`）；
       - 读取刚写入的执行元数据行并提交事务。
- **`200` 返回**（固定顶层键序 `["linked", "execution", "plan", "plan_json"]`）：
  ```json
  {
    "linked": true,
    "execution": {
      "execution_id": "r01",
      "root_instance_id": "r01",
      "stage": "goal",
      "entry_type": "def/goal/goal@1",
      "entry_type_name": "目标",
      "status": "已就绪",
      "has_plan": true,
      "created_at": "2026-12-18T10:30:00",
      "updated_at": "2026-12-18T10:30:00"
    },
    "plan": {
      "format": "baton-plan/1",
      "entry_type": "def/goal/goal@1",
      "static_types": [ ... ],
      "dynamic_slots": [ ... ],
      "type_plans": [ ... ]
    },
    "plan_json": "{\n  \"format\": \"baton-plan/1\",\n  ...\n}\n"
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`IDENTIFIER_INVALID`（`400`）、`TYPE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`NOT_FINALIZED`（`400`）、`PLAN_PREVIEW_STALE`（`409`）、`STORAGE_CONFLICT`（`409`）。

### 2. 带当前状态确认依据作废未结束执行

- **方法与路径**：`POST /api/executions/void`
- **对应内核能力**：`link.void_execution`（附加接口层必填确认依据 `expected_current`）
- **请求体**（必填顶层键 `execution_id`、`expected_current`，可选顶层键 `superseded_by`；`expected_current` 仅允许且必填三个子键：`stage`、`entry_type`、`status`）：
  ```json
  {
    "execution_id": "r01",
    "superseded_by": "r02",
    "expected_current": {
      "stage": "goal",
      "entry_type": "def/goal/goal@1",
      "status": "已就绪"
    }
  }
  ```
- **逐层检查顺序、锁与写事务原子性规则**：
  1. **第 1 层：严格 UTF-8 与外层结构、键检查（锁外）**：
     - 空体、非法 UTF-8、BOM、重复键、尾部多余 token、顶层非对象或空对象 `{}`，或任意顶层键值为 `null`、`[]`、`{}`（含 `"superseded_by": null`），或 `expected_current` 不是 JSON 对象 → `400 FORMAT_STRUCTURE_INVALID`；
     - 顶层含 `execution_id`、`superseded_by`、`expected_current` 以外的任何键（含 `"state"`） → `400 FORMAT_KEY_UNKNOWN`；
     - 顶层缺少 `execution_id` 或 `expected_current` → `400 FORMAT_KEY_MISSING`。
  2. **第 2 层：参数词法与 `expected_current` 子对象检查（锁外，按固定先后）**：
     - ① 先查 `execution_id`：非字符串或不匹配实例标识词法 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；
     - ② 若给出 `superseded_by`：非字符串或不匹配 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；若 `superseded_by.equals(execution_id)` 自指取代自身 → `400 FORMAT_VALUE_INVALID`；
     - ③ 再查 `expected_current` 子对象：任意子键值为 `null`、`[]`、`{}` → `400 FORMAT_STRUCTURE_INVALID`；含 `stage`、`entry_type`、`status` 以外的未知子键 → `400 FORMAT_KEY_UNKNOWN`；缺少 `stage`、`entry_type`、`status` 任一子键 → `400 FORMAT_KEY_MISSING`；`stage` 不是合法标识符（`^[a-z][a-z0-9_]*$`）、`entry_type` 不是合法带版本静态类型名（`def/…@版本`）、或 `status` 不是 `"已创建"` / `"已就绪"` / `"执行中"` / `"已结束"` 四种合法状态名之一 → `400 FORMAT_VALUE_INVALID`。
  3. **第 3 层：共享公平锁与同一写事务（`TypeLibraryLock` + `JdbcTransactions.write`）内行锁比对与原位作废**：
     - ① 查目标 `execution_id`（`length <= 32` 且以 `SELECT ... FOR UPDATE` 锁定当前执行元数据）：不存在 → `404 EXECUTION_NOT_FOUND`；
     - ② 若传了 `superseded_by`，查其在 `run_execution` 中存在（`length <= 32`）：不存在 → `404 EXECUTION_NOT_FOUND`；
     - ③ 将当前行的 `(stage, entry_type, status)` 与请求携带的 `expected_current` 逐项严格比对：只要任一项不一致（例如打开作废确认弹窗时为 `"已就绪"`，确认前已被另一请求先行作废变为 `"已结束"` 或状态已推进），立即无条件回滚并报 **`409 EXECUTION_STATE_CHANGED`**；
     - ④ 若当前行 `status` 已为 `"已结束"`（且调用方 `expected_current.status` 传的就是 `"已结束"`），回滚并报 **`409 EXECUTION_ALREADY_ENDED`**；
     - ⑤ 调用 `LinkRuntimeService.voidExecutionOnConnection` 原位更新 `run_execution` 的 `status = 'ENDED'`、`outcome = 'VOIDED'`、`ended_at`、`superseded_by_id` 与 `updated_at`，**永久原样保留 `run_ident` 中的标识行（落实 `G3` 不删不复用）与 `run_plan` 中的计划快照行（落实 `V9`、`R5` 不删不改）**，读取更新后的完整元数据行提交事务并返回。
- **`200` 返回**（顶层固定单键 `["execution"]`）：
  ```json
  {
    "execution": {
      "execution_id": "r01",
      "root_instance_id": "r01",
      "stage": "goal",
      "entry_type": "def/goal/goal@1",
      "entry_type_name": "目标",
      "status": "已结束",
      "outcome": "已作废",
      "superseded_by": "r02",
      "has_plan": true,
      "created_at": "2026-12-18T10:30:00",
      "updated_at": "2026-12-18T10:36:00",
      "ended_at": "2026-12-18T10:36:00"
    }
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_ALREADY_ENDED`（`409`）。

---

## 五、与阶段 3 里程碑及后续步骤（`5.9`、`6.2`、`8.1`）的边界与演进衔接

1. **阶段 3 里程碑闭环支撑**：
   - 步骤 `3.4` 通过上述 6 个接口在顶栏独立一级页签 `执行`（`#executions`）上完整承接阶段 3 里程碑要求：“对样例集的入口类型生成执行计划，在页面上逐项核对”。
   - 同时通过 `POST /api/executions/prepare` → 类型库标为不再推荐 / 新建设计升版级联 → `POST /api/executions/void` → `GET /api/executions/plan` 的完整业务链路，在页面与接口层直接验证规范 `七 V9`（被执行用过的版本不可删除，且执行作废或类型库演进后，当时固化的 `baton-plan/1` 执行计划快照永久原样保留可读）。
2. **与验证台第 5 层（`/api/workbench/*`）的边界**：
   - 验证台第 5 层（`link.*` 共 7 项能力）服务于基于前置 `state` 的自包含回归测试与单能力手动试验，保持通用 JSON 结果树展示；
   - `/api/executions/*` 面向主库中的真实已定稿类型库与运行表提供持久化业务能力，禁止夹带 `"state"`，二者在内核层同源共用 `me.mzj.baton.lang.link.*`。
3. **后续阶段在 `/api/executions` 命名空间下的同路径演进**：
   - **步骤 `5.1`–`5.9`（最小抽取闭环与执行查看页）**：在已生成的 `"已就绪"` 执行及 `run_plan` 快照基础上，于 `/api/executions` 下增量扩展原始数据素材登记、启动/继续执行（状态由 `"已就绪"` 流转至 `"执行中"`）、实例树与字段值出处定位、问题清单及 AI 调用记录读取接口，前端直接在 `执行` 页签详情视图扩展实例运行面板；
   - **步骤 `6.2`–`6.4`（引导回答与结束判定）**：在 `/api/executions` 下扩展引导问题读取、人工回答提交（生成补充素材文档与人工注解、触发局部或向上传递重新生成）与结束判定（`"已结束"` 下的 `"完成"` / `"未完成"`）；
   - **步骤 `8.1`–`8.4`（多环节执行链与新版本重跑）**：启用 `run_execution.upstream_execution_id` 与 `L3` 输入相容性检查，上游环节重新执行或按新版本重跑（`V8`）时，自动将依赖旧上游输出的下游执行作废并写入 `superseded_by`，与本步落地的执行元数据模型及作废保留机制无缝衔接。
