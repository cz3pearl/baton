# 链接与执行计划接口设计

> 日期：2026-12-18（步骤 5.9 原位扩展阶段 5 执行启动、继续与运行态查询接口；步骤 6.2 原位扩展人工引导提问、补充回答、记为暂缺接口及 `ExecutionRuntime.annotations` 快照；步骤 6.3 在 `POST /api/executions/answer` 原位启用影响范围判定与本环节传递终点向下重新生成；步骤 6.4 接入三分支结束判定、扩展 `ExecutionRuntime.pending_missing_confirmation` 单源待确认切片并新增 `POST /api/executions/confirm-missing-temp` 暂缺人工确认接口）
> 依据：《元逻辑》（版本/文件见 `AGENTS.md` 第 5 节）一、1–3，五、1–9，五、11–16（含 G1–G4），六，七 V9；测试能力与语义 `docs/tests/README.md` 第三节第 7–10 小节；库表设计 `docs/design/db-schema.md`（原则 R1–R7）；用户拍板决定 `docs/process/decisions.md`（`DEC-20261218-01` 的 `Q1-A`、`Q2-A`，`DEC-20261227-01` 的 `Q1-A`、`Q2-A`、`Q3-A`，以及 `DEC-20261216-02`、`DEC-20261217-02`、`DEC-20261226-01`、`DEC-20261229-01`、`DEC-20261229-02`）；类型库接口设计 `docs/design/type-library-api.md`；页面设计 `docs/design/execution-plan-pages.md`
> 对应计划：实施计划（版本/文件见 `AGENTS.md` 第 5 节）第四节第 3.4 步、第 5.9 步、第 6.2 步、第 6.3 步、第 6.4 步

---

## 一、运行前提与通用约定

1. **单实例部署、跨模块共用公平锁、单连接无自死锁架构与全局唯一单向锁序**：
   - Baton 服务以**单实例**方式部署运行。
   - 链接、执行计划与运行查看服务（`ExecutionPlanService`，共 **13 个 HTTP 接口**：5 个只读查询与预览接口 + 8 个带确认依据的操作接口）与类型库服务（`TypeLibraryService`，全部 `/api/type-library/*` 只读查询、预演核验与写接口）**共用同一把模块级公平锁单例 `TypeLibraryLock`（`new ReentrantLock(true)`）全程串行执行**。
   - **锁外前置校验与锁内完整连接生命周期**：所有接口的严格 UTF-8 解码、严格 JSON 语法与键集合核对、`GET` 查询参数及标量/子结构词法校验（环节标识 `stage`、入口类型名 `entry_type`、执行标识 `execution_id` / `superseded_by`、问题标识 `problem_id`、提问字段 `asking_field`、问题与回答/记暂缺文本、人工确认决定 `decision`、待确认暂缺字段位置列表 `expected_missing_fields`、待确认暂缓校验定义位置列表 `expected_deferred_checks`、确认依据子对象结构与取值、启动素材 `raw_docs` / `materials`、可选模型实例标识 `model_instance`）均在获取 `TypeLibraryLock` 之前完成，非法输入不占用全局公平锁；进入 `TypeLibraryLock` 后才从数据源借出数据库连接，在锁内执行全部 SQL 查询、重算或行锁比对确认依据、分配 `run_ident`、写入或更新运行表，完成事务提交或回滚并关闭归还连接之后才释放公平锁。该边界从根源上消除了并发定稿、一律级联升版或标为不再推荐与依赖树链接预览、准备执行、计划读取、启动/继续执行、引导回答/记暂缺、暂缺人工确认及运行态快照读取交错时的多语句读取撕裂隐患。
   - **单连接无自死锁架构**：
     - 内核 `RunRuntimeService` 在开启写事务时，首条 SQL 调用 `LinkRuntimeService.lockExecutionMetadataById(conn, execRowId)` 执行 `SELECT ... FROM run_execution WHERE id = ? FOR UPDATE`，随后获取跨执行共享账本公平锁 `UnitRuntimeService.sharedCrossExecutionLedgerLock()`。若业务层先开启外层连接对同一 `run_execution` 行执行 `FOR UPDATE` 核对 `expected_current`，并在未提交时调用内部另开第二条连接的方法，第二条连接对同一行重入 `FOR UPDATE` 必然产生自死锁。
     - 为彻底消除双连接自死锁并保持 `me.mzj.baton.lang.*` 纯内核边界，`RunRuntimeService` 定义与锁内第 3 层核对顺序严格一一对应的三阶段纯内核守卫接口 `RunRuntimeService.Stage5LockedGuard`（含 `verifyExpectedCurrent`、`verifyPlanSupported`、`resolveModelProvider` 三个分阶段钩子）、同连接结果读取接口 `RunRuntimeService.LockedOutcomeReader<R, T>`（及子接口 `LockedResultReader<T>`）及同连接业务入口 `executeStartStage5WithGuard` / `executeResumeStage5WithGuard` / `executeGuideQuestionStage5WithGuard` / `executeAnswerWithImpactStage5WithGuard`（步骤 `6.2` 曾使用的 `executeAnswerLocalStage5WithGuard` 仍保留在内核供不带影响判定的单元回归） / `executeMarkMissingTempStage5WithGuard` / `executeConfirmMissingTempStage5WithGuard`：`POST /api/executions/start`、`/resume`、`/guide-question`、`/answer`、`/mark-missing-temp`、`/confirm-missing-temp` 全程只打开**唯一一条** JDBC 写事务 `Connection`，在同一连接上依次完成第 3 层分阶段前置校验、AI 调用或重生成/暂缺/人工确认收口推进以及提交前的运行态响应快照构造（其中 `/confirm-missing-temp` 为零 AI 模型依赖，注入不调用 `resolveModelProvider` 的零模型守卫）；同时底层真实模型调用适配器 `RealModelInvocationBackend` → `AiService.invokeInstanceRawForFramework` 仅对 `ai_model_instance`、`ai_provider_config` 执行无锁只读 `SELECT`，不开启写事务、不访问 `run_*`、不调用独立 `persistCallLog`（运行期调用日志统一由 `AiRuntimeService.callOnConnection` 在该同一写事务连接上落库）。
   - **全局唯一单向锁序**：
     - 全部 `/api/executions/*` 事务操作接口（`prepare`、`void`、`start`、`resume`、`guide-question`、`answer`、`mark-missing-temp`、`confirm-missing-temp`）的锁获取顺序严格固定为单向无环：
       `① TypeLibraryLock（模块级公平锁 new ReentrantLock(true)） → ② 单条 JDBC 写事务 Connection 上 SELECT ... FROM run_execution WHERE id = ? FOR UPDATE（仅主键记录锁） → ③ UnitRuntimeService.sharedCrossExecutionLedgerLock()`；
     - 释放顺序严格反向：先在该唯一 `Connection` 上完成 `conn.commit()` 或 `conn.rollback()` 并关闭归还连接、释放 `UnitRuntimeService.sharedCrossExecutionLedgerLock()`，最后释放 `TypeLibraryLock`。
   - **运行态一致性跨表只读快照**：
     - `GET /api/executions/runtime` 在 `TypeLibraryLock` 公平锁内调用 `JdbcTransactions.readConsistentSnapshot(dataSource, ...)`（`TRANSACTION_REPEATABLE_READ` 一致性只读事务，读取完成后无条件执行 `rollback()` 并恢复原连接状态，纯只读零写库），在同一 `Connection` 内一次性读取 `run_execution`、`run_material_doc`、`run_instance`（含字段状态、提取结果与值出处）、`run_problem`（含候选出处与处理经过）、`run_unassigned`、`run_annotation`（及 `run_annotation_evidence`）、`ai_call_log` 以及无草稿类型目录 `JdbcTypeCatalog.onConnection(conn).withoutDrafts()`，关闭归还连接后再释放 `TypeLibraryLock`，保证跨表引用严格闭合无撕裂。
2. **分层纯净性与单一真源边界**：
   - 语言、链接与运行内核层（`me.mzj.baton.lang.*`，含 `link`、`src`、`inst`、`eval`、`prob`、`ai`、`unit`、`run`）保持纯 JDK 标准库、Jackson（`com.fasterxml.jackson.*`）与 JDK `javax.sql.DataSource` / `java.sql.*` 实现，**零 Spring / Spring MVC 及上层业务包依赖**（仅挂载 Jackson 类路径即可独立通过 `javac` 编译）。
   - 服务与 Web 接口层（`me.mzj.baton.execution.*`、`me.mzj.baton.web.ExecutionPlanController`）同源复用 `LinkRuntimeService`、`DependencyTreeResolver`、`ExecutionPlanBuilder`、`ExecutionPlanValidator`、`SrcRuntimeService`（含同连接读取本执行素材快照的 `queryMaterialDocsOfExecutionOrdered`）、`InstRuntimeService`、`InstStateExporter`、`ProbRuntimeService`、`ProbStateExporter`、`RunUnassignedRepository`、`ReconStateExporter`、`RunAnnotationRepository`（含 `querySnapshotsOfExecutionOrdered` 与全局唯一序列化真源 `toAnnotationJson`）、`GuideStateExporter`（`toGuideQuestionResultJson`）、`GuideTargetSelector`、`AiRuntimeService`（含实测毫秒耗时 `duration_ms` 写入及同连接读取本执行日志的 `queryCallLogsOfExecutionOrdered`）、`InstanceRenderContext`、`InstanceSentenceRenderer`、`RunRuntimeService`、`CanonicalJsonPrinter`、`TypePackageReader.parseStrictJson` 与 `TypeLibraryRequestParser.decodeStrictUtf8`，不在业务服务层复制核心 SQL、列宽约束分类、平行状态序列化或平行句子渲染逻辑。
   - `ExecutionPlanService(DataSource, TypeLibraryLock)` 双参兼容构造函数（供非 Spring 测试直接实例化）内部基于同一 `DataSource` 装配本地 `ProviderConfigRepository`、`ModelInstanceRepository`、`AiCallLogRepository`、`AiConfigManagementService`、`AiService` 与 `RealModelInvocationBackend` 时，采用 `ApiKeyCryptoService.withRawKeyMaterial(...)` 纯内存密钥材料，绝不触碰宿主机 `~/.baton/master.key`。
3. **基础路径、鉴权与请求追踪日志**：
   - 所有接口统一挂载在基础路径 `/api/executions` 下。
   - 自动接入 `/api/*` 统一令牌鉴权（`ApiTokenAuthFilter`：配置 `baton.security.api-token` 时须携带 `X-Baton-Token` 或 `Authorization: Bearer <token>`，未通过返回 `401`）与统一请求追踪日志（`ApiRequestLoggingFilter`，携带与回写 `X-Request-Id`）。
4. **路径与参数位置（含 `/` 类型名不入 URL 路径段）**：
   - 类型全名包含 `/`（如 `def/goal/goal@1`），**一律经 JSON 请求体或 `GET` 查询参数传递，绝不放进 URL 路径段**（避免容器拒绝路径段中转义后的 `%2F`）。
   - 执行列表、单条摘要详情、计划快照读取与运行态快照读取使用 `GET` 查询参数；链接/计划预览、准备执行、作废执行、启动执行、继续执行、生成引导问题、提交补充回答、记为暂缺与暂缺人工确认使用 `POST` 的 UTF-8 JSON 请求体（`Content-Type: application/json`）。
5. **严格 UTF-8 / JSON 请求解析与多余键（含测试专用键）拦截**：
   - 全部 `POST` 请求体先经严格 UTF-8 解码（拒绝空请求体、非法 UTF-8 字节序列、UTF-8 BOM `U+FEFF`），再经严格 JSON 解析（拒绝同一对象内重复键、根元素后尾部多余内容）；顶层必须为非空 JSON 对象 `{...}`，且顶层与确认依据子对象内任一属性值均不得为 `null`、空对象 `{}` 或未显式放行的空数组 `[]`（唯独 `POST /api/executions/confirm-missing-temp` 的 `expected_deferred_checks` 在活跃树无因暂缺暂缓的校验时允许传空数组 `[]`；其余字段含 `expected_missing_fields` 传 `[]` 一律报 `400 FORMAT_STRUCTURE_INVALID`）。
   - 严格按各接口白名单核对顶层键与确认依据子对象键：出现任何未声明的多余键（包括测试专用的 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`、`"root_params"`，以及零 AI 模型依赖的 `/confirm-missing-temp` 传入 `"model_instance"`）一律在锁外报 `400 FORMAT_KEY_UNKNOWN`；缺少任何必填键或必填子键一律报 `400 FORMAT_KEY_MISSING`。
6. **链接校验未通过返回 `HTTP 200` + `linked: false`**：
   - 只读链接与计划预览（`POST /api/executions/preview`）在 `entry_type` 词法合法但依赖树未通过 `L1` 或 `L2` 校验时，按规范 `五、11`“链接时出现的问题，执行不开始”返回 `HTTP 200` 与 `{"linked": false, "outcome": "执行未开始", "problems": [...]}`，不写库、零 `run_ident` 消耗。
   - 准备执行（`POST /api/executions/prepare`）要求调用方必带通过态预览确认依据 `expected_preview`；若预览通过后、确认保存前类型库状态发生变化导致锁内重算变为 `linked: false`，则按预览依据过期回滚并返回 `HTTP 409 PLAN_PREVIEW_STALE`（零 `run_ident` 消耗）。
7. **数据库 `DATETIME` 字面时间原样格式化与无值可选键省略**：
   - 接口返回的全部时间字段（`created_at`、`updated_at`、`ended_at`、`plan_created_at` 以及 `material_docs[*].created_at`、`ai_call_logs[*].created_at`）统一通过 `ResultSet.getObject(col, LocalDateTime.class)` 读取数据库 `DATETIME` 列存储的字面时间截断到秒原样格式化为 `"yyyy-MM-dd'T'HH:mm:ss"`，**不做任何时区换算**；可空列与条件字段在无值时**一律直接省略对应 JSON 键，绝不写 `null`**。
8. **确认写操作必带确认依据防并发覆盖**：
   - 凡页面上用户看清当前预览计划或执行状态后点击确认才触发的写操作，请求体必须携带确认依据快照：
     - 准备执行（`POST /api/executions/prepare`）：必填 `expected_preview: {entry_type, plan_json}`；锁与同一写事务内重算链接校验与规范计划文本，一旦链接未通过或 `plan_json` 有任一字符不一致，立即无条件回滚并报 `409 PLAN_PREVIEW_STALE`（尚未调用全局标识分配器，零 `run_ident` 消耗）；
     - 作废执行（`POST /api/executions/void`）、启动执行（`POST /api/executions/start`）、继续执行（`POST /api/executions/resume`）、生成引导问题（`POST /api/executions/guide-question`）、提交补充回答（`POST /api/executions/answer`）、记为暂缺（`POST /api/executions/mark-missing-temp`）与暂缺人工确认（`POST /api/executions/confirm-missing-temp`）：必填 `expected_current: {stage, entry_type, status}`；在公平锁与单连接写事务内按主键 `FOR UPDATE` 读取目标执行当前元数据逐项比对，任一项不一致立即无条件回滚并报 `409 EXECUTION_STATE_CHANGED`（严格先于 `run_plan` 存在性与状态合法性判断）；此外 `/answer`（必传 `problem_id`、`asking_field`）与 `/mark-missing-temp`（必传 `problem_id`）强制执行问题级活跃待引导防串位核对（当目标执行仍处于 `"执行中"` 但目标问题已被另一并发请求回答或记为暂缺时，无条件回滚并报 `409 PROBLEM_NOT_AWAITING_GUIDE`），`/confirm-missing-temp`（必传 `expected_missing_fields`、`expected_deferred_checks`）强制执行待确认暂缺字段与暂缓校验双集合精确比对（任一集合与活跃实例树真实快照不一致时，零副作用回滚并报 `409 MISSING_CONFIRMATION_STALE`）。
9. **明确排除的内部原语与沙盒测试通道**：
   - 依据 `DEC-20261218-01`（`Q2-A`）与 `DEC-20261227-01`（`Q1-A`、`Q2-A`），业务 `/api/executions/*` 接口与页面**不暴露**步骤 `3.1` 内部无计划的空 `createExecution`、独立全局标识分配 `allocateIds`，也不接受步骤 `5.1` 骨架步骤脚本 `step_script`、阶段 4–5 假 AI 脚本 `fake_ai`、沙盒预置状态 `state` 或虚拟模型旁路标识 `"fake-default"`（测试脚本与沙盒状态仅在验证台 `/api/workbench/*` 使用）。通过业务接口准备生成的执行记录自落库起即处于 `"已就绪"`（`PLANNED`）状态并一对一绑定 `run_plan` 快照（若库中存在底层测试预置的 `"已创建"` 态无计划执行记录，只读列表、摘要详情与运行态快照均如实返回 `200` 且 `has_plan: false`，读取计划及携带匹配 `expected_current` 启动/继续执行时返回 `404 PLAN_NOT_FOUND`）。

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

### 2. 错误码与 HTTP 状态码字面映射表（全量 37 项，零 `default` 分支）

`LinkErrorCode`（14 项）、`ExecutionPlanApiErrorCode`（4 项：`PLAN_PREVIEW_STALE`、`EXECUTION_STATE_CHANGED`、`DYNAMIC_TYPE_NOT_SUPPORTED`、`DEFAULT_MODEL_NOT_CONFIGURED`）与业务可达 `RunErrorCode`（28 项：`RunErrorCode` 共 32 项扣除 4 项验证台测试专用错误码，其中与 `LinkErrorCode` 同名重合 9 项：`14 + 4 + 28 - 9 = 37`）的并集共 **37 项**（`400` 共 14 项、`404` 共 7 项、`409` 共 14 项、`502` 共 2 项），在 `ExecutionPlanErrorMapper` 中通过**零 `default` 通配分支**的穷尽 `switch` 一一映射，且与 `docs/design/type-library-api.md` 第二节中所有同名错误码的 HTTP 状态码完全一致。

> **测试专用错误码隔离红线**：`RunErrorCode` 中仅服务于验证台脚本测试的 4 项错误码——`STEP_SCRIPT_INVALID`、`STEP_SCRIPT_NO_MATCH`、`FAKE_AI_SCRIPT_INVALID`、`FAKE_AI_NO_MATCH`——严禁泄漏到业务 HTTP 层；`ExecutionPlanErrorMapper` 对这 4 个枚举分支显式抛出 `IllegalStateException`，不纳入业务 HTTP 错误码表。

| 错误码 | 来源枚举 | HTTP 状态码 | 分类 | 触发条件说明 |
|---|---|---:|---|---|
| `FORMAT_STRUCTURE_INVALID` | `LinkErrorCode` / `RunErrorCode` | `400` | 格式与写法不对 | 请求体非合法 UTF-8 / 严格 JSON（空体、BOM、重复键、尾部多余内容）、顶层非对象或空对象、字段值为 `null` / `{}` 或未放行的 `[]`（仅 `/confirm-missing-temp` 的 `expected_deferred_checks` 允许 `[]`）、确认依据非对象，`raw_docs` 与 `materials` 同时给出，`raw_docs[*]` 元素为 `null` / `{}`，或 `expected_missing_fields` / `expected_deferred_checks` 非 JSON 数组 |
| `FORMAT_KEY_UNKNOWN` | `LinkErrorCode` / `RunErrorCode` | `400` | 格式与写法不对 | 请求体顶层、确认依据子对象或 `raw_docs[*]` 元素对象包含未声明键（含 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`、`"root_params"` 等测试专用键，以及 `/confirm-missing-temp` 传入 `"model_instance"`） |
| `FORMAT_KEY_MISSING` | `LinkErrorCode` / `RunErrorCode` | `400` | 格式与写法不对 | 请求体顶层、确认依据子对象或 `raw_docs[*]` 元素对象缺少必填键，或 `/start` 同时缺少 `raw_docs` 与 `materials` |
| `FORMAT_VALUE_INVALID` | `LinkErrorCode` / `RunErrorCode` | `400` | 格式与写法不对 | 查询筛选 `status` 非法、`superseded_by` 自指自身、确认依据子字段取值不合规范/与目标不一致、`raw_docs` / `materials` 类型非法、`raw_docs[*].source` 取值非法、`question_text` 纯空白或含控制字符、`provided_by` / `provide_when` 含控制字符或英文双引号、`asking_field` 不属于目标问题的待引导字段集合、`/confirm-missing-temp` 的 `decision` 非 `"确认完成"`/`"放弃"` 或位置非字段级/非校验成员或含重复项，或 `model_instance` 标识词法不合法 |
| `IDENTIFIER_INVALID` | `LinkErrorCode` / `RunErrorCode` | `400` | 格式与写法不对 | `/prepare` 的环节标识 `stage` 或 `/answer` 的提问字段 `asking_field` 非字符串或不符合规范 `一、1` 标识符词法（`^[a-z][a-z0-9_]*$`） |
| `TYPE_INVALID` | `LinkErrorCode` | `400` | 格式与写法不对 | `/preview` 或 `/prepare` 的 `entry_type` 非字符串、词法不合法或为动态类型路径 `{…}` |
| `TYPE_BUILTIN` | `LinkErrorCode` | `400` | 格式与写法不对 | `entry_type` 为内置类型 `def/core/…` |
| `NOT_FINALIZED` | `LinkErrorCode` | `400` | 格式与写法不对 | `entry_type` 为不带 `@版本` 的静态类型全名 |
| `EXECUTION_ID_INVALID` | `LinkErrorCode` / `RunErrorCode` | `400` | 格式与写法不对 | `execution_id` 或 `superseded_by` 缺失、非字符串或不符合实例标识词法（`^[a-z][a-z0-9]*$`） |
| `PROBLEM_ID_INVALID` | `RunErrorCode` | `400` | 格式与写法不对 | `/answer` 或 `/mark-missing-temp` 的 `problem_id` 非字符串或不符合问题标识词法（`p<正整数>`，不带前导零） |
| `INSTANCE_POSITION_INVALID` | `RunErrorCode` | `400` | 格式与写法不对 | `/confirm-missing-temp` 的 `expected_missing_fields[*]` 元素非字符串或不符合规范 `一、3` 实例位置词法 |
| `DEF_POSITION_INVALID` | `RunErrorCode` | `400` | 格式与写法不对 | `/confirm-missing-temp` 的 `expected_deferred_checks[*]` 元素非字符串或不符合规范 `一、3` 定义位置词法 |
| `MATERIAL_POSITION_INVALID` | `RunErrorCode` | `400` | 格式与写法不对 | `/start` 的 `materials[*]` 元素非字符串或不符合规范 `一、3` 素材位置词法（`src/dN` 或 `src/dN/起~止`） |
| `MATERIAL_CONTENT_EMPTY` | `RunErrorCode` | `400` | 格式与写法不对 | `/start` 的 `raw_docs[*]` 正文或 `/answer` 的 `answer_text` 非字符串、为空、纯空白或包含 `NUL`（`\u0000`）字符 |
| `VERSION_NOT_FOUND` | `LinkErrorCode` | `404` | 找不到 | 指定的已定稿版本 `def/…@版本` 在类型库中不存在 |
| `EXECUTION_NOT_FOUND` | `LinkErrorCode` / `RunErrorCode` | `404` | 找不到 | 指定的 `execution_id` 或 `superseded_by` 指向的执行记录不存在 |
| `PLAN_NOT_FOUND` | `LinkErrorCode` / `RunErrorCode` | `404` | 找不到 | 指定的执行记录存在，但 `run_plan` 中无对应的执行计划快照（如处于 `"已创建"` 态） |
| `PROBLEM_NOT_FOUND` | `RunErrorCode` | `404` | 找不到 | `/answer` 或 `/mark-missing-temp` 指定的 `problem_id` 在本执行中不存在 |
| `FIELD_NOT_DECLARED` | `RunErrorCode` | `404` | 找不到 | `/answer` 指定的 `asking_field` 在目标问题宿主复合类型中未声明 |
| `MATERIAL_DOC_NOT_FOUND` | `RunErrorCode` | `404` | 找不到 | `/start` 的 `materials[*]` 引用了本执行尚未登记的素材文档 `src/dN` |
| `MODEL_INSTANCE_NOT_FOUND` | `RunErrorCode` | `404` | 找不到 | 显式指定的 `model_instance`（含虚拟标识 `"fake-default"`）在 `ai_model_instance` 表中不存在 |
| `STORAGE_CONFLICT` | `LinkErrorCode` / `RunErrorCode` | `409` | 与现状冲突 | 违反运行表唯一键、`CHECK` 约束或超出数据库 `VARCHAR` 列宽上限（整单回滚，零脏数据） |
| `EXECUTION_ALREADY_ENDED` | `LinkErrorCode` | `409` | 与现状冲突 | `/void` 目标执行已处于 `"已结束"` 状态（完成、未完成或已作废），不能再次作废 |
| `PLAN_PREVIEW_STALE` | `ExecutionPlanApiErrorCode` | `409` | 与现状冲突 | `/prepare` 锁与写事务内重算链接未通过或规范计划文本与 `expected_preview.plan_json` 不一致（整单回滚零标识消耗） |
| `EXECUTION_STATE_CHANGED` | `ExecutionPlanApiErrorCode` | `409` | 与现状冲突 | 锁与单连接行锁内实测 `{stage, entry_type, status}` 与确认依据 `expected_current` 不一致（整单回滚） |
| `EXECUTION_STATE_INVALID` | `RunErrorCode` | `409` | 与现状冲突 | `/start` 目标执行当前状态不是 `"已就绪"`；`/resume`、`/guide-question`、`/answer`、`/mark-missing-temp`、`/confirm-missing-temp` 目标执行当前状态不是 `"执行中"`；或 `/confirm-missing-temp` 活跃树仍含 `"待处理"`/`"待引导"`/`"受阻"` 字段、尚未完成终态还原检查、存在未结有效问题或无任何 `"暂缺"` 字段（整单回滚） |
| `DYNAMIC_TYPE_NOT_SUPPORTED` | `ExecutionPlanApiErrorCode` | `409` | 与现状冲突 | 执行计划包含阶段 7 动态类型槽位（`dynamic_slots` 非空）或非阶段 5 静态字段种类（整单回滚零标识消耗） |
| `ENTRY_PARAMS_UNBOUND` | `RunErrorCode` | `409` | 与现状冲突 | 单环节执行入口类型声明了未绑定的依据参数（需阶段 8 执行链绑定，整单回滚） |
| `ROOT_INSTANCE_NOT_FOUND` | `RunErrorCode` | `409` | 与现状冲突 | 目标 `"执行中"` 执行不存在未作废的存活根复合实例（整单回滚） |
| `NO_GUIDANCE_PENDING` | `RunErrorCode` | `409` | 与现状冲突 | `/guide-question` 目标执行的当前活跃实例树不存在任何未结 `"待引导"` 问题（严格先于模型可用性检查，整单回滚） |
| `PROBLEM_NOT_AWAITING_GUIDE` | `RunErrorCode` | `409` | 与现状冲突 | `/answer` 或 `/mark-missing-temp` 指定的 `problem_id` 当前不处于活跃待引导状态（如已结案、已被接替或宿主实例已作废，整单回滚） |
| `MISSING_CONFIRMATION_STALE` | `RunErrorCode` | `409` | 与现状冲突 | `/confirm-missing-temp` 提交的 `expected_missing_fields` 或 `expected_deferred_checks` 集合与活跃实例树当前真实暂缺字段或因暂缺暂缓校验集合不一致（整单回滚） |
| `MATERIAL_RANGE_OUT_OF_BOUNDS` | `RunErrorCode` | `409` | 与现状冲突 | `/start` 的 `materials[*]` 码点区间结束位置超过对应素材文档的 `char_count`（整单回滚） |
| `DEFAULT_MODEL_NOT_CONFIGURED` | `ExecutionPlanApiErrorCode` | `409` | 与现状冲突 | 省略 `model_instance` 时，`ai_model_instance` 表中无 `is_default = 1` 的默认模型实例（整单回滚） |
| `MODEL_INSTANCE_DISABLED` | `RunErrorCode` | `409` | 与现状冲突 | 目标或默认模型实例未启用、关联通道未启用，或通道可用性检查未就绪（如缺 API Key / CLI 不可用，整单回滚） |
| `AI_INVOCATION_FAILED` | `RunErrorCode` | `502` | 模型调用失败 | 调用期底层真实模型 HTTP/CLI 请求抛错或超时（已提交前序合法进度与末尾 `FAILED` `ai_call_log`，`annotations` 零新增） |
| `AI_OUTPUT_INVALID` | `RunErrorCode` | `502` | 模型输出不合格 | 调用期真实模型回复未通过严格 JSON 契约或原文引文唯一定位复核（已提交前序合法进度与带原始 `reply` 的末尾 `FAILED` `ai_call_log`，不写入 `ai_cache`，`annotations` 零新增） |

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

## 五、阶段 5 执行启动、增量继续与运行态快照查询接口（步骤 5.9，3 个）

### 1. 接口 7：携带确认依据启动阶段 5 执行

- **方法与路径**：`POST /api/executions/start`
- **对应内核能力**：`run.execute`（注入 `RealModelInvocationBackend` 调用真实可用模型实例，固定 `promptVersion = "v1"`，附加接口层必填确认依据 `expected_current` 与 `RunRuntimeService.Stage5LockedGuard` 三阶段锁内守卫）
- **请求体**：
  - 必填顶层键：`execution_id`、`expected_current`（仅允许且必填 3 个子键 `stage`、`entry_type`、`status`）；
  - 二选一互斥必填顶层键：`raw_docs`（内联登记 1 份或多份原始数据文档并作为根实例初始素材）或 `materials`（使用本执行已登记素材位置列表启动）；两者同时缺失报 `400 FORMAT_KEY_MISSING`，两者同时给出报 `400 FORMAT_STRUCTURE_INVALID`（逐函数对齐 `reference_run.py#_check_start_body_layer1`）；
  - 可选顶层键：`model_instance`（满足 `^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$` 的模型实例标识；省略时在锁内自动解析 `ai_model_instance` 中 `is_default = 1` 的默认模型实例）；
  - 严禁传入 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"` 等任何未声明键，一经出现一律在锁外报 `400 FORMAT_KEY_UNKNOWN`。
  ```json
  {
    "execution_id": "r01",
    "expected_current": {
      "stage": "team_s1",
      "entry_type": "def/sample/list/team@1",
      "status": "已就绪"
    },
    "raw_docs": [
      {
        "source": "原始数据",
        "content": "研发一组由林晓峰带队，成员包括林晓峰与陈予安。"
      },
      "补充名单：陈予安兼任副组长。"
    ],
    "model_instance": "openai-default"
  }
  ```
- **第 1 → 2 → 3 层确定性检查顺序、单连接锁序与事务边界**：
  1. **第 1 层：严格 UTF-8 与外层结构、键检查（锁外）**：
     - 空体、非法 UTF-8、BOM、重复键、尾部多余 token、顶层非对象或空对象 `{}`，或任意顶层属性值（`execution_id`、`expected_current`、`raw_docs`、`materials`、`model_instance`）为 `null`、`[]`、`{}`，或 `expected_current` 不是 JSON 对象 → `400 FORMAT_STRUCTURE_INVALID`；
     - 顶层含 `execution_id`、`expected_current`、`raw_docs`、`materials`、`model_instance` 以外的任何键（含 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`） → `400 FORMAT_KEY_UNKNOWN`；
     - 顶层缺少 `execution_id` 或 `expected_current` → `400 FORMAT_KEY_MISSING`；
     - `raw_docs` 与 `materials` 二选一核对：两者均未给出 → `400 FORMAT_KEY_MISSING`；两者同时给出 → `400 FORMAT_STRUCTURE_INVALID`。
  2. **第 2 层：参数词法与子结构检查（锁外，按固定先后）**：
     - ① 先查 `execution_id`：非字符串或不匹配实例标识词法 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；
     - ② 再查 `expected_current` 子对象：任意子键值为 `null`、`[]`、`{}` → `400 FORMAT_STRUCTURE_INVALID`；含 `stage`、`entry_type`、`status` 以外的未知子键 → `400 FORMAT_KEY_UNKNOWN`；缺少 `stage`、`entry_type`、`status` 任一子键 → `400 FORMAT_KEY_MISSING`；`stage` 不是合法标识符、`entry_type` 不是合法带版本静态类型名（`def/…@版本`）、或 `status` 不是 `"已创建"` / `"已就绪"` / `"执行中"` / `"已结束"` 四种状态名之一 → `400 FORMAT_VALUE_INVALID`；
     - ③ 再查 `raw_docs` 或 `materials`（逐函数对齐 `reference_run.py#_validate_raw_docs_or_materials_layer2` 与 `RunCapabilities#parseRawDocsLayer2`）：
       - 若传 `raw_docs`：非 JSON 数组 → `400 FORMAT_VALUE_INVALID`；按元素下标 `0..n-1` 依次检查——元素为 `null` 或空对象 `{}` → `400 FORMAT_STRUCTURE_INVALID`；元素为字符串简写时（等价于 `source = "原始数据"`），为空、纯空白或含 `\u0000` → `400 MATERIAL_CONTENT_EMPTY`；元素为非空对象时，任一子键值为 `null`、`[]`、`{}` → `400 FORMAT_STRUCTURE_INVALID`，含 `"content"`、`"source"` 以外的未知子键 → `400 FORMAT_KEY_UNKNOWN`，缺少 `"content"` → `400 FORMAT_KEY_MISSING`，给出 `"source"` 但非字符串或不属于 `{"原始数据", "用户补充"}` → `400 FORMAT_VALUE_INVALID`（省略默认 `"原始数据"`），`"content"` 非字符串、为空、纯空白或含 `\u0000` → `400 MATERIAL_CONTENT_EMPTY`；其他非字符串且非对象的元素（数字、布尔、数组） → `400 FORMAT_VALUE_INVALID`；
       - 若传 `materials`：非 JSON 数组 → `400 FORMAT_VALUE_INVALID`；按元素下标 `0..n-1` 依次核对每项必须为符合规范 `一、3` 素材位置词法（`src/dN` 或 `src/dN/起~止`）的字符串，否则 → `400 MATERIAL_POSITION_INVALID`；
     - ④ 最后查可选 `model_instance`：若给出，非字符串或不匹配 `^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$` → `400 FORMAT_VALUE_INVALID`。
  3. **第 3 层：共享公平锁与单条 JDBC 写事务连接内分阶段前置核对（`TypeLibraryLock` → `RunRuntimeService.executeStartStage5WithGuard`；在写入任何 `run_material_doc`、`run_ident`、`run_instance` 之前严格按 ①–⑧ 执行，任一失败整单 `rollback`）**：
     - ① 执行记录存在性并按主键 `SELECT ... FROM run_execution WHERE id = ? FOR UPDATE` 加排他锁（随后获取 `UnitRuntimeService.sharedCrossExecutionLedgerLock()`）：`execution_id.length() > 32` 或 `run_execution` 不存在 → `404 EXECUTION_NOT_FOUND`；
     - ② `Stage5LockedGuard.verifyExpectedCurrent(lockedMeta)`：将库中当前 `{stage, entry_type, status}` 与 `expected_current` 逐项严格比对，任一不一致 → **`409 EXECUTION_STATE_CHANGED`**（严格先于 `run_plan` 存在性与状态合法性判断）；
     - ③ `run_plan` 快照存在性核对：目标执行无 `run_plan` 行（如预置 `"已创建"` 态且客户端携带匹配的 `status: "已创建"`） → `404 PLAN_NOT_FOUND`；
     - ④ 执行状态核对：当前状态必须为 `"已就绪"`（`PLANNED`），否则（如客户端携带匹配的 `"执行中"` 或 `"已结束"` 调用 `/start`） → `409 EXECUTION_STATE_INVALID`；
     - ⑤ `Stage5LockedGuard.verifyPlanSupported(storedPlan, planIndex)`（阶段 7 未实现动态类型前置整单回滚保护）：若 `storedPlan.plan().path("dynamic_slots")` 非空，或 `PlanSnapshotIndex` 中任一 `TypePlanEntry` 存在 `FieldPlanEntry.valueKind()` 不属于 `{"内置值类型", "静态复合类型", "引用"}`（如定义字段或使用动态类型的字段），立即抛 **`409 DYNAMIC_TYPE_NOT_SUPPORTED`** 回滚；
     - ⑥ 入口依据参数核对：入口类型 `entryTp.params()` 非空（需阶段 8 执行链绑定） → `409 ENTRY_PARAMS_UNBOUND`；
     - ⑦ 若走 `materials` 分支，核对本执行已登记素材文档存在性（引用不存在的 `src/dN` → `404 MATERIAL_DOC_NOT_FOUND`）与 1-based Unicode 码点区间上界（`end > char_count` → `409 MATERIAL_RANGE_OUT_OF_BOUNDS`）；
     - ⑧ `Stage5LockedGuard.resolveModelProvider(conn)`（真实模型实例解析与可用性核对，**严禁 `"fake-default"` 虚拟旁路**）：
       - 省略 `model_instance` 时：在同一连接查询 `ai_model_instance WHERE is_default = 1 ORDER BY id ASC LIMIT 1`；无默认实例行 → **`409 DEFAULT_MODEL_NOT_CONFIGURED`**；存在但实例未启用、关联通道未启用或 `AiConfigManagementService.evaluateAvailability` 返回 `!available()`（如 HTTP 通道缺 `baseUrl` / `apiKey` 或 CLI 命令不可用） → `409 MODEL_INSTANCE_DISABLED`；
       - 显式传入 `model_instance`（含传入 `"fake-default"`）时：查询 `ai_model_instance WHERE instance_key = ?`；不存在 → `404 MODEL_INSTANCE_NOT_FOUND`；未启用、通道未启用或 `evaluateAvailability` 返回 `!available()` → `409 MODEL_INSTANCE_DISABLED`。
  4. **单连接执行推进、三分支结束判定与提交 / 回滚边界**：
     - 前置核对全部通过后，在同一写事务连接上依次登记 `raw_docs`（若为 `raw_docs` 分支）、将 `run_execution` 流转为 `"执行中"`、创建根复合实例（标识等于 `execution_id`），并以 `promptVersion = "v1"`、`resolvedProvider.instanceKey()` 与 `RealModelInvocationBackend` 驱动 `Stage5ExecutionEngine(..., isResume = false)` 执行两阶段调度（第一阶段字段与校验不动点推进 + 第二阶段自底向上终态还原检查与实例完结），在事务末尾单次执行步骤 `6.4` **三分支结束判定**（`Stage5ExecutionEngine.finalizeExecutionEnding64`，严格对齐规范 `五、16`）：
       - **分支 1（自动完成）**：活跃业务复合实例树无 `"待处理"`、`"待引导"`、`"受阻"`、`"暂缺"` 字段，活跃根实例为 `"已完成"` 且本执行无未结非被取代问题（已交给设计的 `"派发不足"`、`"未归属"` 等已有 `outcome`，不阻碍完成） → 将执行流转为 `"已结束"` / `"完成"`；
       - **分支 2（含受阻自动结束为未完成）**：活跃业务复合实例树无 `"待处理"` 且无 `"待引导"` 字段，且存在至少 `1` 个 `"受阻"` 字段（即便活跃树同时存在 `"暂缺"` 字段，亦不等待人工确认直接按本分支收口；无受阻字段的活跃子实例已在第二阶段按四项充要条件完结为 `"已完成"`，含受阻字段的实例及其祖先保持 `"处理中"`） → 将执行流转为 `"已结束"` / `"未完成"`；
       - **分支 3（保持执行中）**：其余情况（仍存在 `"待引导"` 字段，或无 `"待处理"`/`"待引导"`/`"受阻"` 但存在 `"暂缺"` 字段等待接口 13 人工确认） → 保持 `"执行中"`（无 `outcome`）；
     - **正常完结或暂停（`HTTP 200`）**：在 `conn.commit()` 之前经 `LockedResultReader` 在同一事务连接上构造完整运行态快照 JSON，提交事务并返回 `HTTP 200`（响应结构与接口 9 `GET /api/executions/runtime` 完全同构）；
     - **调用期模型失败（`HTTP 502`）**：调用期触发 `AI_INVOCATION_FAILED` 或 `AI_OUTPUT_INVALID` 时，**提交当前写事务**（按规范第六部分完整保留已登记素材、已流转的 `"执行中"` 状态、前序已确认实例字段与末尾 `FAILED` `ai_call_log`，不合格输出绝不写入 `ai_cache`），映射返回 `HTTP 502`；
     - **存储约束冲突（`HTTP 409`）**：任意阶段触发运行表唯一键/检查约束或超出列宽上限（`STORAGE_CONFLICT`）时，**整单原子回滚**（数据库状态 `after == before`），映射返回 `HTTP 409`。
- **`200` 返回**：与本章第 3 小节接口 9（`GET /api/executions/runtime`）的顶层键序及全部子切片结构**完全同构**。
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`MATERIAL_POSITION_INVALID`（`400`）、`MATERIAL_CONTENT_EMPTY`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）、`MATERIAL_DOC_NOT_FOUND`（`404`）、`MODEL_INSTANCE_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_STATE_INVALID`（`409`）、`DYNAMIC_TYPE_NOT_SUPPORTED`（`409`）、`ENTRY_PARAMS_UNBOUND`（`409`）、`MATERIAL_RANGE_OUT_OF_BOUNDS`（`409`）、`DEFAULT_MODEL_NOT_CONFIGURED`（`409`）、`MODEL_INSTANCE_DISABLED`（`409`）、`STORAGE_CONFLICT`（`409`）、`AI_INVOCATION_FAILED`（`502`）、`AI_OUTPUT_INVALID`（`502`）。

### 2. 接口 8：携带确认依据增量继续阶段 5 执行

- **方法与路径**：`POST /api/executions/resume`
- **对应内核能力**：`run.resume`（注入 `RealModelInvocationBackend` 调用真实可用模型实例，固定 `promptVersion = "v1"`，附加接口层必填确认依据 `expected_current` 与 `RunRuntimeService.Stage5LockedGuard` 三阶段锁内守卫）
- **请求体**（必填顶层键 `execution_id`、`expected_current`；可选顶层键 `model_instance`；其他任何键含 `"raw_docs"`、`"materials"`、`"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"` 一律在锁外报 `400 FORMAT_KEY_UNKNOWN`）：
  ```json
  {
    "execution_id": "r01",
    "expected_current": {
      "stage": "team_s1",
      "entry_type": "def/sample/list/team@1",
      "status": "执行中"
    },
    "model_instance": "openai-default"
  }
  ```
- **第 1 → 2 → 3 层确定性检查顺序、单连接锁序与事务边界**：
  1. **第 1 层：严格 UTF-8 与外层结构、键检查（锁外）**：
     - 空体、非法 UTF-8、BOM、重复键、尾部多余 token、顶层非对象或空对象 `{}`，或任意顶层属性值（`execution_id`、`expected_current`、`model_instance`）为 `null`、`[]`、`{}`，或 `expected_current` 不是 JSON 对象 → `400 FORMAT_STRUCTURE_INVALID`；
     - 顶层含 `execution_id`、`expected_current`、`model_instance` 以外的任何键 → `400 FORMAT_KEY_UNKNOWN`；
     - 顶层缺少 `execution_id` 或 `expected_current` → `400 FORMAT_KEY_MISSING`。
  2. **第 2 层：参数词法与 `expected_current` 子对象检查（锁外，按固定先后）**：
     - ① 先查 `execution_id`：非字符串或不匹配 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；
     - ② 再查 `expected_current` 子对象（结构、键白名单与 3 字段词法/状态名规则同 `/start`） → `400`；
     - ③ 最后查可选 `model_instance`：若给出，非字符串或不匹配 `^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$` → `400 FORMAT_VALUE_INVALID`。
  3. **第 3 层：共享公平锁与单条 JDBC 写事务连接内分阶段前置核对（`TypeLibraryLock` → `RunRuntimeService.executeResumeStage5WithGuard`，严格按 ①–⑦ 执行，任一失败整单 `rollback`）**：
     - ① 执行记录存在性并按主键 `SELECT ... FROM run_execution WHERE id = ? FOR UPDATE` 加排他锁（随后获取 `UnitRuntimeService.sharedCrossExecutionLedgerLock()`）：不存在 → `404 EXECUTION_NOT_FOUND`；
     - ② `Stage5LockedGuard.verifyExpectedCurrent(lockedMeta)`：比对当前 `{stage, entry_type, status}` 与 `expected_current`，任一不一致 → **`409 EXECUTION_STATE_CHANGED`**（严格先于 `run_plan` 存在性与状态合法性判断）；
     - ③ `run_plan` 快照存在性核对：不存在 → `404 PLAN_NOT_FOUND`；
     - ④ 执行状态核对：当前状态必须为 `"执行中"`（`RUNNING`），否则 → `409 EXECUTION_STATE_INVALID`；
     - ⑤ `Stage5LockedGuard.verifyPlanSupported(storedPlan, planIndex)`：阶段 7 未实现动态类型前置保护 → **`409 DYNAMIC_TYPE_NOT_SUPPORTED`**；
     - ⑥ 存活根实例与入口参数核对：查询本执行 `node_kind = 'COMPOSITE' AND parent_instance_id IS NULL AND voided = 0` 的存活根复合实例，不存在 → `409 ROOT_INSTANCE_NOT_FOUND`；核对存活根实例在 `PlanSnapshotIndex` 中的 `rootTp`（`rootTp == null` 抛 `StateRejectedException`；当 `!rootTp.params().isEmpty()` 时，在业务同连接入口 `executeResumeStage5WithGuard` 中显式抛 `RunException(RunErrorCode.ENTRY_PARAMS_UNBOUND, ...)` 映射为 **`409 ENTRY_PARAMS_UNBOUND`**，同时保持既有测试入口 `RunRuntimeService#resume` / `resumeWithBackend` 与 `RunErrorCode.RESUME_ALLOWED` 白名单不变）；
     - ⑦ `Stage5LockedGuard.resolveModelProvider(conn)`（无顶层 `materials` 输入，同源调用第 3 阶段钩子）：真实模型实例解析与通道可用性核对（省略无默认 → `409 DEFAULT_MODEL_NOT_CONFIGURED`；显式不存在或 `"fake-default"` → `404 MODEL_INSTANCE_NOT_FOUND`；未启用或 `!available()` → `409 MODEL_INSTANCE_DISABLED`）。
  4. **单连接增量恢复、三分支结束判定与提交 / 回滚边界**：
     - 前置核对通过后，在同一连接上以 `promptVersion = "v1"`、`resolvedProvider.instanceKey()` 与 `RealModelInvocationBackend` 驱动 `Stage5ExecutionEngine(..., isResume = true)` 从中断处增量恢复推进（通过 `seedPreExecutedChecksForResume` 与 `ai_cache` 复用，绝不重抽已确认字段、不重跑暂停前已完结通过的校验），结算可能残留的已作废子树悬空未结用户问题后，在事务末尾单次执行与 `/start` 完全同源的步骤 `6.4` **三分支结束判定**（流转为 `"已结束"` / `"完成"`、`"已结束"` / `"未完成"` 或保持 `"执行中"`）；
     - `HTTP 200`（同连接读取完整运行态快照后提交事务）、`HTTP 502`（`AI_INVOCATION_FAILED` / `AI_OUTPUT_INVALID` 提交已推进进度与末尾 `FAILED` `ai_call_log`）、`HTTP 409 STORAGE_CONFLICT`（整单回滚）边界与 `/start` 完全一致。
- **`200` 返回**：与本章第 3 小节接口 9（`GET /api/executions/runtime`）**完全同构**。
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）、`MODEL_INSTANCE_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_STATE_INVALID`（`409`）、`DYNAMIC_TYPE_NOT_SUPPORTED`（`409`）、`ROOT_INSTANCE_NOT_FOUND`（`409`）、`ENTRY_PARAMS_UNBOUND`（`409`）、`DEFAULT_MODEL_NOT_CONFIGURED`（`409`）、`MODEL_INSTANCE_DISABLED`（`409`）、`STORAGE_CONFLICT`（`409`）、`AI_INVOCATION_FAILED`（`502`）、`AI_OUTPUT_INVALID`（`502`）。

### 3. 接口 9：单次执行全量运行态一致性只读快照

- **方法与路径**：`GET /api/executions/runtime`
- **查询参数**：
  - `execution_id`（必填）：执行标识（实例标识格式）。
- **逐层检查顺序与一致性只读快照边界**：
  1. **锁外词法检查**：`execution_id` 缺失、为空字符串或不匹配 `LexChars.isInstanceId`（`^[a-z][a-z0-9]*$`） → `400 EXECUTION_ID_INVALID`；
  2. **锁内一致性只读快照查询**（`TypeLibraryLock` + `JdbcTransactions.readConsistentSnapshot` 同一 `Connection`）：
     - ① 查 `run_execution` 中是否存在该 `execution_id`（`length <= 32`），不存在 → `404 EXECUTION_NOT_FOUND`；
     - ② **四态全量可读与 `V9` 解耦**：只要执行记录存在，对 `"已创建"`、`"已就绪"`、`"执行中"`、`"已结束"` **全部四种状态均返回 `HTTP 200`**（尚未启动的执行省略 `active_root_instance_id` 与 `rendered_root`，`type_metadata` 为 `{}`，其余数组为 `[]`，`ai_call_summary` 五项计数全为 `0`）；全程通过 `InstanceRenderContext.onConnection(conn, execRowId)` 读取无草稿类型定义并完成句子渲染，**不读取、不重算 `run_plan`**。
- **`200` 返回顶层固定键序与各切片精确定义**：
  - **顶层固定键序**（未启动或启动前作废态固定 **9 键**；常规已启动态［仍含 `"待处理"` / `"待引导"` 或调用期 `502` 中断］及一切 `"已结束"` 态［`"完成"` / `"未完成"` / `"已作废"`］固定 **11 键**；待人工确认暂缺收敛态固定 **12 键**；无值条件键一律直接省略，绝不输出 `null`）：
    `["execution", "active_root_instance_id"?, "rendered_root"?, "pending_missing_confirmation"?, "type_metadata", "material_docs", "instances", "problems", "unassigned", "annotations", "ai_call_summary", "ai_call_logs"]`
  - **各切片字段定义与排序规则**：
    1. **`execution`**：与 `GET /api/executions/detail` 完全同源的 `ExecutionPlanJsonFormatter.formatExecutionMetadata` 对象，固定键序 `["execution_id", "root_instance_id", "stage", "entry_type", "entry_type_name", "status", "outcome"?, "superseded_by"?, "has_plan", "created_at", "updated_at", "ended_at"?]`。
    2. **`active_root_instance_id` 与 `rendered_root`（成对出现的条件键）**：仅当本执行存在 `node_kind == COMPOSITE && parent_instance_id == null && !voided` 的唯一存活根复合实例时输出（否则两键同时省略）；`active_root_instance_id` 为存活根实例标识（发生根实例重新生成后更新为新根实例标识），`rendered_root` 为经 `InstanceRenderContext.onConnection(conn, execRowId)` + `InstanceSentenceRenderer.renderCompositeInstance` 单一真源渲染的顶层完整句子。
    3. **`pending_missing_confirmation`（可选单源待确认暂缺切片，步骤 `6.4`）**：
       - **输出充要条件**（由 `RunRuntimeService.computePendingMissingConfirmationOnConnection` 在同一只读快照连接上零 AI 模型依赖机械判定）：当且仅当 ① `execution.status == "执行中"`；② 本执行已保存 `run_plan` 快照，且计划不含动态类型构件、入口类型无未绑定依据参数；③ 存在唯一未作废存活根复合实例；④ 活跃业务复合实例树（排除 `R6` 内置定义数据复合节点）全部实例均无 `"待处理"`、`"待引导"`、`"受阻"` 字段，且全部已完成终态 `"还原检查"`（`hasCompletedTerminalReconstruct`）；⑤ 本执行无未结（`outcome == null`）且未被后续问题 `cause_problem_id` 接替的问题；⑥ 活跃业务复合实例树至少含 `1` 个 `"暂缺"` 字段时，紧跟 `"rendered_root"` 之后、`"type_metadata"` 之前输出；任一条件不满足（含存在 `"受阻"` 字段自动收口为 `"已结束"` / `"未完成"` 或人工确认后流转为 `"已结束"`）严格省略该键（不输出 `null`）。
       - **内部结构**：固定 2 键顺序 `["missing_fields", "deferred_checks"]`：
         - `missing_fields`（非空字符串数组，`len >= 1`）：按实例 `S4` 字段交错深入子实例的前序遍历排列的全部活跃 `"暂缺"` 字段实例位置（如 `"inst/schedule_s1[r01]/start_at"`）；
         - `deferred_checks`（字符串数组，允许 `0` 项 `[]`）：按活跃业务复合实例先序遍历（每实例内先按 `S4` 已确认非空字段的暂缓 `field_checks`、再按 `1..k` 暂缓 `type_checks`）首次出现顺序保序去重列出的全部因 `"暂缺"` 未能判定的校验定义位置 `at`（如 `"def/sample/time/schedule@1#类型校验4"`）；前端直接单源消费并回传至 `POST /api/executions/confirm-missing-temp`，绝不在浏览器端重算或猜测暂缓校验。
    4. **`type_metadata`**：按 `instances[*].type` 首次出现顺序收集的类型显示元数据字典（`instances` 为空时为 `{}`），键为类型名（如 `"def/sample/list/team@1"`），每个值固定键序 `["type", "name", "sentence", "fields"]`；其中 `fields` 按该复合类型 `S4` 字段声明顺序排列，键为字段标识符 `<field_ident>`，值固定键序 `["name", "quantity", "type"?, "ref_target"?]`（`type` 与 `ref_target` 按字段定义二选一输出，直接取自 `InstanceRenderContext.requireCompositeTypeDef`，零 N+1 查询）。
    5. **`material_docs`**：由 `SrcRuntimeService.queryMaterialDocsOfExecutionOrdered(conn, execRowId)`（返回内嵌记录 `SrcRuntimeService.ExecutionMaterialDocSnapshot`，同源复用 `run_material_doc` 双自 `LEFT JOIN` SQL 还原替换链并读取 `created_at` 与 `content`，不改动既有 `MaterialDocRecord` 与 `SrcStateExporter`）按 `doc_no ASC` 排列，每项固定键序 `["doc", "doc_no", "source", "char_count", "replaces_doc"?, "replaced_by"?, "created_at", "content"]`（`doc` 为 `"src/d" + doc_no`，`char_count` 为 Unicode 码点总数）。
    6. **`instances`**：本执行全部 `node_kind == COMPOSITE` 实例（含活跃实例树节点与 `voided == true` 的历史已作废实例）按 `run_instance.id ASC` 排列；每项在 `InstStateExporter.toInstanceJson(snap)` 固定键序 `["instance_id", "execution_id", "position", "node_kind", "type_kind", "type", "parent_instance_id"?, "parent_field"?, "item_seq"?, "status", "voided", "void_reason"?, "voided_by"?, "materials", "fields"]` 末尾追加 `"rendered_sentence"`（均由单一真源 `InstanceSentenceRenderer.renderCompositeInstance` 渲染）。内部 `materials[*]` 固定键序 `["position", "source"]`；`fields[*]` 按 `S4` 顺序排列，固定键序 `["field", "quantity", "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?, "items"? | "result"?]`；提取结果（列表元素多前导 `"item_seq"`、`"item_id"`、`"item_position"` 三键）固定键序 `[("item_seq", "item_id", "item_position")?, "value_kind", ("value" | "child_instance_id" | "ref_position", "ref_target_id"), "source", "status", "blocked_by_problem"?, "provided_by"?, "provide_when"?]`，其中 `source` 固定键序 `["kind", "basis_positions"?, "materials"]`。
    7. **`problems`**：本执行全部问题记录按 `problem_no ASC` 排列，每项与 `ProbStateExporter.toProblemJson` 完全一致，固定键序 `["problem_id", "problem_no", "execution_id", "kind", "position_kind", "position", "candidate_sources"?, "found_at", "judgment", "cause_problem_id"?, "steps", "hand_to"?, "outcome"?]`。
    8. **`unassigned`**：本执行全部未归属素材片段记录（`RunUnassignedRepository.querySnapshotsOfExecutionOrdered`）按 `run_unassigned.id ASC` 排列，每项与 `ReconStateExporter.toUnassignedJson` 完全一致，固定键序 `["instance_id", "seq", "position", "status", "eliminated", "eliminated_by_instance_id"?, "eliminated_by_field"?, "reported_problem_id"?]`。
    9. **`annotations`**：本执行全部人工引导回答注解记录（`RunAnnotationRepository.querySnapshotsOfExecutionOrdered(conn, execRowId)`，实时沿 `run_instance` 父链派生位置，严守 `R3` 位置不冗余落库与 `R7` 追加只读原则）按 `annotation_no ASC` 排列，每项由全局唯一序列化真源 `RunAnnotationRepository.toAnnotationJson` 构造，固定键序为 `["annotation_id", "annotation_no", "execution_id", "asking_instance_id", "asking_position", "asking_field", "problem_id", "material_doc", "question_text", "impact_status", "target_instance_id"?, "target_position"?, "evidence_positions"?, "impact_reason"?, "regen_start_instance_id"?, "new_start_instance_id"?]`（`annotation_id` 为 `"a" + annotation_no`；仅 `impact_status == "PROPAGATED"` 时输出 `target_instance_id`、`target_position`、`evidence_positions`；仅 `"NO_PROPAGATE"` 或 `"PROPAGATED"` 时输出 `impact_reason`；仅已触发重新生成时成对输出 `regen_start_instance_id` 与 `new_start_instance_id`）。
    10. **`ai_call_summary`**：固定 5 键统计对象 `["total_calls", "cache_hit_calls", "model_invoked_calls", "succeeded_calls", "failed_calls"]`（`total_calls == cache_hit_calls + model_invoked_calls == succeeded_calls + failed_calls`）。
    11. **`ai_call_logs`**：由 `AiRuntimeService.queryCallLogsOfExecutionOrdered(conn, execRowId)`（返回内嵌记录 `AiRuntimeService.ExecutionAiCallLogSnapshot`，按 `WHERE execution_id = ? ORDER BY id ASC` 单一真源查询，不改动既有 `AiStateExporter`）返回本执行关联的全部 `ai_call_log`，每项固定键序 `["seq", "log_id", "call_kind"?, "prompt_version"?, "instance_key"?, "provider_type"?, "model_id"?, "cache_hit", "fingerprint"?, "instance_position"?, "status", "duration_ms", "created_at", "prompt", "reply"?, "error_message"?]`（`seq` 为本执行内从 `1` 起连续序号，`log_id` 为 `ai_call_log.id`，`duration_ms` 为实测毫秒耗时且 `cache_hit == true` 时为 `0`）。
  ```json
  {
    "execution": {
      "execution_id": "r01",
      "root_instance_id": "r01",
      "stage": "person_s1",
      "entry_type": "def/sample/basic/person@1",
      "entry_type_name": "人",
      "status": "已结束",
      "outcome": "完成",
      "has_plan": true,
      "created_at": "2026-12-29T10:00:00",
      "updated_at": "2026-12-29T10:00:02",
      "ended_at": "2026-12-29T10:00:02"
    },
    "active_root_instance_id": "r01",
    "rendered_root": "林晓峰，身高1.75米，是会员，无外号，余额不详。",
    "type_metadata": {
      "def/sample/basic/person@1": {
        "type": "def/sample/basic/person@1",
        "name": "人",
        "sentence": "{name}[，{age}岁 | ]，身高{height}米，{is_member}会员，[外号有{nicknames} | 无外号]，[余额{balance}元 | 余额不详]。",
        "fields": {
          "name": {
            "name": "姓名",
            "quantity": "必填",
            "type": "def/core/text"
          }
        }
      }
    },
    "material_docs": [
      {
        "doc": "src/d1",
        "doc_no": 1,
        "source": "原始数据",
        "char_count": 21,
        "created_at": "2026-12-29T10:00:01",
        "content": "林晓峰身高1.75米，目前已登记为正式会员"
      }
    ],
    "instances": [
      {
        "instance_id": "r01",
        "execution_id": "r01",
        "position": "inst/person_s1[r01]",
        "node_kind": "COMPOSITE",
        "type_kind": "STATIC",
        "type": "def/sample/basic/person@1",
        "status": "已完成",
        "voided": false,
        "materials": [
          {
            "position": "src/d1",
            "source": "原始数据"
          }
        ],
        "fields": [ ... ],
        "rendered_sentence": "林晓峰，身高1.75米，是会员，无外号，余额不详。"
      }
    ],
    "problems": [],
    "unassigned": [],
    "annotations": [],
    "ai_call_summary": {
      "total_calls": 6,
      "cache_hit_calls": 0,
      "model_invoked_calls": 6,
      "succeeded_calls": 6,
      "failed_calls": 0
    },
    "ai_call_logs": [
      {
        "seq": 1,
        "log_id": 1,
        "call_kind": "抽取",
        "prompt_version": "v1",
        "instance_key": "openai-default",
        "provider_type": "OPENAI_COMPATIBLE_HTTP",
        "model_id": "gpt-4o-mini",
        "cache_hit": false,
        "fingerprint": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
        "instance_position": "inst/person_s1[r01]/name",
        "status": "SUCCESS",
        "duration_ms": 18,
        "created_at": "2026-12-29T10:00:01",
        "prompt": "...",
        "reply": "{\"found\":true,\"result\":\"林晓峰\",\"evidence_quotes\":[\"林晓峰\"]}"
      }
    ]
  }
  ```
- **可能错误码**：`EXECUTION_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）。

---

## 六、阶段 6 人工引导提问、补充回答（含影响范围判定）、记为暂缺与暂缺人工确认接口（步骤 6.2、6.3、6.4，4 个）

### 1. 接口 10：按位置先序生成首条待引导项的自然语言引导问题

- **方法与路径**：`POST /api/executions/guide-question`
- **对应内核能力**：`unit.guide_question`（注入 `RealModelInvocationBackend` 调用真实可用模型实例，固定 `promptVersion = "v1"`，附加接口层必填确认依据 `expected_current` 与 `RunRuntimeService.Stage5LockedGuard` 三阶段锁内守卫）
- **请求体**（必填顶层键 `execution_id`、`expected_current`；可选顶层键 `model_instance`；严禁传入 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`、`"root_params"` 等未声明键，一经出现一律在锁外报 `400 FORMAT_KEY_UNKNOWN`）：
  ```json
  {
    "execution_id": "r01",
    "expected_current": {
      "stage": "team_s1",
      "entry_type": "def/sample/list/team@1",
      "status": "执行中"
    },
    "model_instance": "openai-default"
  }
  ```
- **第 1 → 2 → 3 层确定性检查顺序与单连接事务边界**：
  1. **第 1 层（锁外）**：严格 UTF-8 / JSON、顶层非空对象、无 `null` / `[]` / `{}` 值、`expected_current` 为 JSON 对象（`400 FORMAT_STRUCTURE_INVALID`） → 顶层未知键拦截（`400 FORMAT_KEY_UNKNOWN`） → 必填键 `execution_id`、`expected_current` 核对（`400 FORMAT_KEY_MISSING`）。
  2. **第 2 层（锁外，按固定先后）**：① `execution_id` 词法（`400 EXECUTION_ID_INVALID`） → ② `expected_current` 子对象结构、键与取值（`400`） → ③ 可选 `model_instance` 词法（`400 FORMAT_VALUE_INVALID`）。
  3. **第 3 层（`TypeLibraryLock` → 单条 JDBC 写事务连接 `run_execution` 主键 `FOR UPDATE` → `sharedCrossExecutionLedgerLock`）**：
     - ① `EXECUTION_NOT_FOUND`（`404`） → ② `expected_current` 比对（`409 EXECUTION_STATE_CHANGED`） → ③ `PLAN_NOT_FOUND`（`404`） → ④ `status != "执行中"` 报 `409 EXECUTION_STATE_INVALID` → ⑤ 静态计划边界核对（`409 DYNAMIC_TYPE_NOT_SUPPORTED`） → ⑥ 存活根实例与入口参数核对（`409 ROOT_INSTANCE_NOT_FOUND` / `409 ENTRY_PARAMS_UNBOUND`）；
     - ⑦ **待引导目标定位（严格先于模型可用性检查）**：调用 `GuideTargetSelector.selectNextAwaitingGuideTarget(ctx)`（按 `S4` 字段交错深入子实例的前序遍历 + 同锚点字段级优先于实例级、`problem_no` 升序，并沿 `cause_problem_id` 谱系仅从已落库 `run_annotation` 收集 `asked_questions` 做满轮清零字段轮询；单值引用字段当前活跃目标候选为 `0` 项时自动降级为 `fill_mode = "抽取"` 开放题）；活跃树无未结待引导问题时立即回滚并返回 **`409 NO_GUIDANCE_PENDING`**；
     - ⑧ 真实模型实例解析与可用性核对（`409 DEFAULT_MODEL_NOT_CONFIGURED` / `404 MODEL_INSTANCE_NOT_FOUND` / `409 MODEL_INSTANCE_DISABLED`）；
     - ⑨ 提问字段实例位置 `asking_position + "/" + asking_field <= 512` 列宽预检（超限回滚报 `409 STORAGE_CONFLICT`）；
     - ⑩ 调用 `"生成引导问题"` AI：**仅向 `ai_cache` 与 `ai_call_log` 追加账本记录，业务运行表（`run_ident`、`run_execution`、`run_material_doc`、`run_instance`、`run_problem`、`run_unassigned`、`run_annotation`）严格零改动**；若模型网关报错或输出不合契约（如选择模式篡改 `options`），提交末尾 `FAILED` `ai_call_log` 并返回 `502 AI_INVOCATION_FAILED` / `502 AI_OUTPUT_INVALID`。
- **`200` 返回**（顶层固定两键顺序 `["guide", "runtime"]`；`guide` 由 `GuideStateExporter.toGuideQuestionResultJson` 构造，固定键序 `["execution_id", "problem_id", "asking_instance_id", "asking_position", "asking_field", "fill_mode", "asked_questions", "question", "options"?]`，仅 `fill_mode == "选择"` 时输出 `options`；`runtime` 与 `GET /api/executions/runtime` 完全同构）：
  ```json
  {
    "guide": {
      "execution_id": "r01",
      "problem_id": "p1",
      "asking_instance_id": "r03",
      "asking_position": "inst/team_s1[r01]/members[r03]",
      "asking_field": "is_member",
      "fill_mode": "选择",
      "asked_questions": [],
      "question": "请确认该团队成员是否为正式会员。",
      "options": ["是", "否"]
    },
    "runtime": { ... }
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）、`MODEL_INSTANCE_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_STATE_INVALID`（`409`）、`DYNAMIC_TYPE_NOT_SUPPORTED`（`409`）、`ROOT_INSTANCE_NOT_FOUND`（`409`）、`ENTRY_PARAMS_UNBOUND`（`409`）、`NO_GUIDANCE_PENDING`（`409`）、`DEFAULT_MODEL_NOT_CONFIGURED`（`409`）、`MODEL_INSTANCE_DISABLED`（`409`）、`STORAGE_CONFLICT`（`409`）、`AI_INVOCATION_FAILED`（`502`）、`AI_OUTPUT_INVALID`（`502`）。

### 2. 接口 11：携带问题确认依据提交用户补充回答、执行影响范围判定并从判定起点重新生成

- **方法与路径**：`POST /api/executions/answer`
- **对应内核能力**：`run.answer_with_impact`（步骤 `6.2` 初始默认 `DEFAULT_LOCAL` 从提问实例重新生成；步骤 `6.3` 原位切换至 `RunRuntimeService.executeAnswerWithImpactStage5WithGuard`，在本环节内执行 `"影响范围判定"` 并从判定起点向下重新生成，外部请求体、37 项错误码映射与 `ExecutionRuntime` 响应结构 100% 兼容；内核保留 `run.answer_local` 供步骤 `6.2` 封板用例独立回归）
- **请求体**（必填顶层 6 键：`execution_id`、`expected_current`、`problem_id`、`asking_field`、`question_text`、`answer_text`——强制必传 `problem_id` 与 `asking_field` 作为问题级并发防串位依据；可选顶层键 `model_instance`；严禁传入 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`、`"root_params"` 等未声明键）：
  ```json
  {
    "execution_id": "r01",
    "expected_current": {
      "stage": "team_s1",
      "entry_type": "def/sample/list/team@1",
      "status": "执行中"
    },
    "problem_id": "p1",
    "asking_field": "is_member",
    "question_text": "请确认该团队成员是否为正式会员。",
    "answer_text": "核实补充：陈予安确认为非会员。",
    "model_instance": "openai-default"
  }
  ```
- **第 1 → 2 → 3 层确定性检查顺序与单连接事务边界**：
  1. **第 1 层（锁外）**：严格 UTF-8 / JSON、顶层非空对象、无 `null` / `[]` / `{}` 值、`expected_current` 为 JSON 对象（`400 FORMAT_STRUCTURE_INVALID`） → 顶层未知键拦截（`400 FORMAT_KEY_UNKNOWN`） → 必填 6 键核对（`400 FORMAT_KEY_MISSING`）。
  2. **第 2 层（锁外，按固定先后）**：① `execution_id`（`400 EXECUTION_ID_INVALID`） → ② `expected_current`（`400`） → ③ `problem_id`（`p<正整数>`，否则 `400 PROBLEM_ID_INVALID`） → ④ `asking_field`（规范标识符，否则 `400 IDENTIFIER_INVALID`） → ⑤ `question_text`（非空白且无控制字符，否则 `400 FORMAT_VALUE_INVALID`） → ⑥ `answer_text`（合法非空素材正文且无 `\u0000`，否则 `400 MATERIAL_CONTENT_EMPTY`） → ⑦ 可选 `model_instance`（`400 FORMAT_VALUE_INVALID`）。
  3. **第 3 层（`TypeLibraryLock` → 单条 JDBC 写事务连接 `run_execution` 主键 `FOR UPDATE` → `sharedCrossExecutionLedgerLock`）**：
     - ①–⑥ 执行存在性、`expected_current` 比对、计划存在性、`status == "执行中"`、静态计划边界及存活根实例/入口参数核对（同接口 10）；
     - ⑦ **目标问题与提问字段防串位核对（严格先于模型可用性检查）**：`problem_id` 在本执行中不存在 → `404 PROBLEM_NOT_FOUND`；不在当前活跃待引导问题集合中（如已被并发回答/记暂缺结案、已被接替或宿主实例已作废） → **`409 PROBLEM_NOT_AWAITING_GUIDE`**；`asking_field` 未在宿主复合类型中声明 → `404 FIELD_NOT_DECLARED`；不属于该问题的当前待引导字段集合 → `400 FORMAT_VALUE_INVALID`；长度超过 `run_annotation.asking_field_ident VARCHAR(128)` → `409 STORAGE_CONFLICT`；
     - ⑧ 真实模型实例解析与可用性核对（`409 DEFAULT_MODEL_NOT_CONFIGURED` / `404 MODEL_INSTANCE_NOT_FOUND` / `409 MODEL_INSTANCE_DISABLED`）；
     - ⑨ **同连接补充登记、影响范围判定、判定起点向下重新生成、注解落表与问题结算**：
       - 登记 `source = "用户补充"` 的新素材文档 `src/dN` 并以 `"用户补充"` 追加至提问实例；
       - 构造自提问实例沿未作废复合父链直至本环节存活根实例的严格祖先链 `[inst_0, ..., inst_d]` 调用 `"影响范围判定"` AI（跨执行命中 `ai_cache` 且 `propagate == true` 时自动将 `target_position` 重绑定为当次真实祖先实例位置）：
         - `propagate == false`：重生成起点为提问实例（作废原因 `"用户补充回答触发本实例重新生成"`），两阶段推进收敛后落表 `NO_PROPAGATE` `run_annotation`（含 `impact_reason`、`regen_start_instance_id`、`new_start_instance_id`）；
         - `propagate == true`：锁定本环节严格上层复合祖先作为传递终点，在 `[src/dN]` 内逐条机械唯一定位 `evidence_quotes` 并保序去重为 `evidence_positions`（定位失败报 `502 AI_OUTPUT_INVALID`），若终点已处于 `"已完成"` 则先回退为 `"处理中"` 并追加 `src/dN`（`"用户补充"`），以传递终点为起点触发重新生成（作废原因 `"影响范围判定向上传递触发终点祖先重新生成"`；单值复合 `"定位出处"` 与列表 `"列项"` 支持多段 `quotes` 按需精准裁剪派发，防止向无关兄弟子实例广播整份补充文档并保证无关兄弟 100% 命中 `ai_cache`），两阶段推进收敛后落表 `PROPAGATED` `run_annotation`（及 `run_annotation_evidence` 子表，含 `target_instance_id`、`target_position`、`evidence_positions`、`impact_reason`、`regen_start_instance_id`、`new_start_instance_id`）；
       - 按从根向下的复合结构槽位路径一对一统一结算本次被作废子树上的全部原活跃未结交用户问题（含旁支顺带消除的问题记 `"已解决（用户补充）"`，同槽位仍衍生新问题串联 `cause_problem_id` 并记 `"用户补充"` 步骤），最后在事务末尾单次执行步骤 `6.4` **三分支结束判定**（无未确认字段且根完成无未结问题时流转为 `"已结束"` / `"完成"`；无 `"待处理"` 与 `"待引导"` 但活跃树仍存在 `"受阻"` 字段时立即自动流转为 `"已结束"` / `"未完成"`；仍含 `"待引导"` 或仅含 `"暂缺"` 待确认时保持 `"执行中"`，仅含 `"暂缺"` 收敛时在响应快照中携带 `pending_missing_confirmation`）；
     - **提交与回滚边界**：正常收敛返回 `HTTP 200`（同连接构造最新 `ExecutionRuntime` 后提交）；`"影响范围判定"` 或后续两阶段重生成推进期间触发 `AI_INVOCATION_FAILED` 或 `AI_OUTPUT_INVALID` 时提交已落库的补充文档、已完成进度与末尾 `FAILED` `ai_call_log`（此时尚未写 `run_annotation`，`annotations` 零新增；若已在重生成阶段落出新实例树，后续可通过 `POST /api/executions/resume` 命中 `ai_cache` 增量续跑并完成已作废子树原待引导问题结算收口）并返回 `HTTP 502`；任意阶段触发 `STORAGE_CONFLICT` 整单原子回滚并返回 `HTTP 409`。
- **`200` 返回**：与第五节接口 9（`GET /api/executions/runtime`）**完全同构**。
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`PROBLEM_ID_INVALID`（`400`）、`IDENTIFIER_INVALID`（`400`）、`MATERIAL_CONTENT_EMPTY`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）、`PROBLEM_NOT_FOUND`（`404`）、`FIELD_NOT_DECLARED`（`404`）、`MODEL_INSTANCE_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_STATE_INVALID`（`409`）、`DYNAMIC_TYPE_NOT_SUPPORTED`（`409`）、`ROOT_INSTANCE_NOT_FOUND`（`409`）、`ENTRY_PARAMS_UNBOUND`（`409`）、`PROBLEM_NOT_AWAITING_GUIDE`（`409`）、`DEFAULT_MODEL_NOT_CONFIGURED`（`409`）、`MODEL_INSTANCE_DISABLED`（`409`）、`STORAGE_CONFLICT`（`409`）、`AI_INVOCATION_FAILED`（`502`）、`AI_OUTPUT_INVALID`（`502`）。

### 3. 接口 12：携带问题确认依据将待引导问题整单记为暂缺并执行级联推进

- **方法与路径**：`POST /api/executions/mark-missing-temp`
- **对应内核能力**：`run.mark_missing_temp`（注入 `RealModelInvocationBackend` 推进其余就绪分支与排除 `"暂缺"` 字段的终态还原检查）
- **请求体**（必填顶层 5 键：`execution_id`、`expected_current`、`problem_id`、`provided_by`、`provide_when`——强制必传 `problem_id` 防并发串位；可选顶层键 `model_instance`；严禁传入测试专用或未声明键）：
  ```json
  {
    "execution_id": "r01",
    "expected_current": {
      "stage": "team_s1",
      "entry_type": "def/sample/list/team@1",
      "status": "执行中"
    },
    "problem_id": "p1",
    "provided_by": "人力资源部",
    "provide_when": "2027-01-20前",
    "model_instance": "openai-default"
  }
  ```
- **第 1 → 2 → 3 层确定性检查顺序与单连接事务边界**：
  1. **第 1 层（锁外）**：严格 UTF-8 / JSON、顶层非空对象、无 `null` / `[]` / `{}` 值、`expected_current` 为 JSON 对象（`400 FORMAT_STRUCTURE_INVALID`） → 顶层未知键拦截（`400 FORMAT_KEY_UNKNOWN`） → 必填 5 键核对（`400 FORMAT_KEY_MISSING`）。
  2. **第 2 层（锁外，按固定先后）**：① `execution_id`（`400 EXECUTION_ID_INVALID`） → ② `expected_current`（`400`） → ③ `problem_id`（`400 PROBLEM_ID_INVALID`） → ④ `provided_by` 与 `provide_when`（均须为无换行、无控制字符、无英文双引号的非空普通文本，否则 `400 FORMAT_VALUE_INVALID`） → ⑤ 可选 `model_instance`（`400 FORMAT_VALUE_INVALID`）。
  3. **第 3 层（`TypeLibraryLock` → 单条 JDBC 写事务连接 `run_execution` 主键 `FOR UPDATE` → `sharedCrossExecutionLedgerLock`）**：
     - ①–⑥ 执行存在性、`expected_current` 比对、计划存在性、`status == "执行中"`、静态计划边界及存活根实例/入口参数核对（同接口 10）；
     - ⑦ 目标问题防串位核对（严格先于模型可用性检查）：`problem_id` 不存在 → `404 PROBLEM_NOT_FOUND`；非活跃待引导状态 → **`409 PROBLEM_NOT_AWAITING_GUIDE`**；
     - ⑧ 真实模型实例解析与可用性核对（`409 DEFAULT_MODEL_NOT_CONFIGURED` / `404 MODEL_INSTANCE_NOT_FOUND` / `409 MODEL_INSTANCE_DISABLED`）；
     - ⑨ `provided_by.length() <= 255 && provide_when.length() <= 255` 列宽预检（超限整单回滚报 `409 STORAGE_CONFLICT`）；
     - ⑩ **同连接作废旧节点、记为暂缺、不动点级联、其余分支推进与三分支结束判定**：对目标问题当前关联的全部 `"待引导"` 字段先作废清理已有的旧复合子实例/列表项叶子节点（`void_reason = "字段记为暂缺而作废旧节点"`）与旧提取值，原子将问题 `outcome` 与关联字段置为 `"暂缺"` 并写入 `provided_by` / `provide_when`；沿活跃树 `plan.dependencies` 与父子传参边循环执行机械不动点暂缺级联（多暂缺入边按计划 `dependencies` 声明顺序取首源，空可选单值路径正常短路），随后推进其余已解锁分支与排除 `"暂缺"` 字段的终态还原检查（`annotations` 不新增），最后单次执行步骤 `6.4` **三分支结束判定**：若活跃树同时存在 `"受阻"` 字段且已无 `"待引导"` 字段，不等人工确认直接自动结束为 `"已结束"` / `"未完成"`（不输出 `pending_missing_confirmation`）；若仍有其他 `"待引导"` 字段则保持 `"执行中"` 继续引导；若已无 `"待处理"`、`"待引导"`、`"受阻"` 字段，则保持 `"执行中"` 并在响应快照中单源输出 `pending_missing_confirmation` 待接口 13 人工确认收口。
- **`200` 返回**：与第五节接口 9（`GET /api/executions/runtime`）**完全同构**。
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`PROBLEM_ID_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）、`PROBLEM_NOT_FOUND`（`404`）、`MODEL_INSTANCE_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_STATE_INVALID`（`409`）、`DYNAMIC_TYPE_NOT_SUPPORTED`（`409`）、`ROOT_INSTANCE_NOT_FOUND`（`409`）、`ENTRY_PARAMS_UNBOUND`（`409`）、`PROBLEM_NOT_AWAITING_GUIDE`（`409`）、`DEFAULT_MODEL_NOT_CONFIGURED`（`409`）、`MODEL_INSTANCE_DISABLED`（`409`）、`STORAGE_CONFLICT`（`409`）、`AI_INVOCATION_FAILED`（`502`）、`AI_OUTPUT_INVALID`（`502`）。

### 4. 接口 13：携带双集合防过期确认依据人工确认暂缺完成或放弃（步骤 6.4，零 AI 模型依赖）

- **方法与路径**：`POST /api/executions/confirm-missing-temp`
- **对应内核能力**：`run.confirm_missing_temp`（`RunRuntimeService.executeConfirmMissingTempStage5WithGuard`，**零 AI 调用、零 AI 模型实例依赖**——即使系统内未配置默认模型或全部 AI 模型实例已停用/删除仍正常可用；零 `run_ident` 消耗；不改动 `run_material_doc`、`run_problem`、`run_unassigned`、`run_annotation`、`ai_cache`、`ai_call_log`）
- **请求体**（**固定 5 个必填顶层键，无任何可选键**：`execution_id`、`expected_current`、`decision`、`expected_missing_fields`、`expected_deferred_checks`；传入 `"model_instance"`、`"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`、`"root_params"` 等任何未声明键一律在锁外报 `400 FORMAT_KEY_UNKNOWN`）：
  ```json
  {
    "execution_id": "r01",
    "expected_current": {
      "stage": "schedule_s1",
      "entry_type": "def/sample/time/schedule@1",
      "status": "执行中"
    },
    "decision": "确认完成",
    "expected_missing_fields": [
      "inst/schedule_s1[r01]/start_at"
    ],
    "expected_deferred_checks": [
      "def/sample/time/schedule@1#类型校验1",
      "def/sample/time/schedule@1#类型校验4"
    ]
  }
  ```
- **第 1 → 2 → 3 层确定性检查优先级与单连接排他事务边界**：
  1. **第 1 层（锁外）**：
     - 空体、非法 UTF-8、BOM、重复键、尾部多余 token、顶层非对象或空对象 `{}`、`expected_current` 非 JSON 对象，或任意顶层键值为 `null`、空对象 `{}`，或**除 `expected_deferred_checks` 之外**的顶层键值为空数组 `[]`（`expected_missing_fields: []` 在第 1 层即报 `400 FORMAT_STRUCTURE_INVALID`；当活跃树无暂缓校验时 `expected_deferred_checks: []` 合法放行） → `400 FORMAT_STRUCTURE_INVALID`；
     - 顶层含上述 5 个必填键以外的任何键（含 `"model_instance"` 及全部测试专用键） → `400 FORMAT_KEY_UNKNOWN`；
     - 顶层缺少 5 个必填键中的任一键 → `400 FORMAT_KEY_MISSING`。
  2. **第 2 层（锁外，严格按左起固定参数先后）**：
     - ① `execution_id`：非字符串或不匹配实例标识词法 `^[a-z][a-z0-9]*$` → `400 EXECUTION_ID_INVALID`；
     - ② `expected_current`：子对象结构、键白名单与 `{stage, entry_type, status}` 取值校验 → `400`；
     - ③ `decision`：必须精确为字符串 `"确认完成"` 或 `"放弃"` → 否则 `400 FORMAT_VALUE_INVALID`；
     - ④ `expected_missing_fields`：非 JSON 数组 → `400 FORMAT_STRUCTURE_INVALID`；第一遍逐项校验元素为字符串且通过 `InstancePosition.parse` → 失败报 `400 INSTANCE_POSITION_INVALID`；第二遍逐项校验路径非空且末段不带 `[id]`（必须是字段级实例位置）且列表内无重复项 → 失败报 `400 FORMAT_VALUE_INVALID`；
     - ⑤ `expected_deferred_checks`：非 JSON 数组 → `400 FORMAT_STRUCTURE_INVALID`；第一遍逐项校验元素为字符串且通过 `DefPosition.parse` → 失败报 `400 DEF_POSITION_INVALID`；第二遍逐项校验成员为 `TypeCheck` 或 `FieldCheck` 且列表内无重复项 → 失败报 `400 FORMAT_VALUE_INVALID`。
  3. **第 3 层（`TypeLibraryLock` → 单条 JDBC 写事务连接 `run_execution` 主键 `FOR UPDATE` → `sharedCrossExecutionLedgerLock`）**：
     - ① 执行记录存在性核对（不存在报 `404 EXECUTION_NOT_FOUND`） → ② `expected_current` 行锁比对（不一致报 `409 EXECUTION_STATE_CHANGED`，**不调用 `resolveModelProvider`**） → ③ `run_plan` 存在性核对（`404 PLAN_NOT_FOUND`） → ④ `status == "执行中"` 核对（不满足如确认完成后重复调用报 `409 EXECUTION_STATE_INVALID`） → ⑤ 静态计划边界核对（`409 DYNAMIC_TYPE_NOT_SUPPORTED`） → ⑥ 存活根复合实例存在性（不存在报 `409 ROOT_INSTANCE_NOT_FOUND`，严格先于活跃树 0 暂缺与依据过期门卫）与入口无未绑定参数核对（`409 ENTRY_PARAMS_UNBOUND`）；
     - ⑦ **活跃树收敛与非空暂缺门卫**：分别收集活跃业务复合实例后序列表 `activePostorder` 与先序列表 `activePreorder`（均排除 `R6` 内置定义数据复合节点）：若任一实例仍含 `"待处理"`、`"待引导"` 或 `"受阻"` 字段，或任一实例尚未完成终态 `"还原检查"`，或本执行存在未结且未被 `cause_problem_id` 接替的问题，或同源计算的 `actual_missing_fields` 为空，一律整单回滚并返回 `409 EXECUTION_STATE_INVALID`；
     - ⑧ **确认依据双集合防过期盲签核对**：比较 `Set(expected_missing_fields) == Set(actual_missing_fields)` 与 `Set(expected_deferred_checks) == Set(actual_deferred_checks)`；任一集合不相等（漏报或多报任一暂缺字段/暂缓校验）立即零副作用回滚并返回 **`409 MISSING_CONFIRMATION_STALE`**；
     - ⑨ **终态封板或放弃流转**：
       - 若 `decision == "确认完成"`：按 `activePostorder` 后序自底向上遍历活跃业务复合实例，仅对 `status != "已完成"` 的实例调用 `completeInstanceOnConnection` 封板为 `"已完成"`（跳过已完成子实例，落实 `G4`），原样保留全部 `"暂缺"` 字段状态及 `provided_by`、`provide_when` 说明，随后调用 `completeExecutionOnConnection` 将执行流转为 `status = "已结束", outcome = "完成"`；
       - 若 `decision == "放弃"`：保持全部实例原状态不封板（含暂缺字段的实例及祖先保持 `"处理中"`），调用 `markExecutionIncompleteOnConnection` 将执行流转为 `status = "已结束", outcome = "未完成"`；
     - 同连接调用 `readRuntimeViewOnConnection` 构造终态 `ExecutionRuntime` 快照（此时已流转为 `"已结束"`，自动不再输出 `pending_missing_confirmation`）后提交事务并返回 `HTTP 200`。
- **`200` 返回**：与第五节接口 9（`GET /api/executions/runtime`）**完全同构**（已结束态固定 11 键）。
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`EXECUTION_ID_INVALID`（`400`）、`INSTANCE_POSITION_INVALID`（`400`）、`DEF_POSITION_INVALID`（`400`）、`EXECUTION_NOT_FOUND`（`404`）、`PLAN_NOT_FOUND`（`404`）、`EXECUTION_STATE_CHANGED`（`409`）、`EXECUTION_STATE_INVALID`（`409`）、`DYNAMIC_TYPE_NOT_SUPPORTED`（`409`）、`ROOT_INSTANCE_NOT_FOUND`（`409`）、`ENTRY_PARAMS_UNBOUND`（`409`）、`MISSING_CONFIRMATION_STALE`（`409`）、`STORAGE_CONFLICT`（`409`）。

---

## 七、与阶段 3 / 5 / 6 里程碑及后续步骤（`7.1`–`7.4`、`8.1`–`8.4`）的边界与演进衔接

1. **阶段 3、阶段 5 与阶段 6（`6.1`–`6.4`）完整闭环支撑**：
   - 步骤 `3.4` 通过接口 1–6 在顶栏独立一级页签 `执行`（`#executions`）上完整承接阶段 3 里程碑要求（“对样例集的入口类型生成执行计划，在页面上逐项核对”）及 `V9` 快照原样保留验证。
   - 步骤 `5.9` 通过接口 7–9（`POST /api/executions/start`、`POST /api/executions/resume`、`GET /api/executions/runtime`）在同一命名空间与公平锁下完整承接阶段 5 里程碑要求（“用样例素材跑通样例集中不含动态类型的部分，问题停在‘待引导’”）。
   - 步骤 `6.2` 通过扩展 `ExecutionRuntime.annotations` 切片并新增接口 10–12（`POST /api/executions/guide-question`、`POST /api/executions/answer`、`POST /api/executions/mark-missing-temp`），支撑按位置先序生成自然语言引导问题、提交补充回答登记素材与人工注解并重新生成，以及给不出时记为暂缺与跨层不动点暂缺级联；步骤 `6.3` 在 `POST /api/executions/answer` 内核原位启用本环节 `"影响范围判定"`，产出 `NO_PROPAGATE` 或 `PROPAGATED` 注解（含 `run_annotation_evidence` 依据出处），并在需传递时将补充素材并入本环节传递终点祖先、结合复合多段 `quotes` 按需派发从终点向下重新生成；步骤 `6.4` 在全部推进接口接入三分支结束判定（完成、含受阻自动未完成、保持执行中），扩展 `ExecutionRuntime.pending_missing_confirmation` 单源待确认切片并新增零 AI 模型依赖的接口 13（`POST /api/executions/confirm-missing-temp`），完整承接阶段 6 里程碑要求（“在页面上回答问题，执行走到‘完成’”及暂缺人工确认完结）。
2. **与验证台第 5–8 层（`/api/workbench/*`）的边界**：
   - 验证台第 5–8 层（`link.*`、`src.*`、`inst.*`、`eval.*`、`prob.*`、`ai.*`、`unit.*`、`run.*`）服务于基于前置 `state` 与 `step_script` / `fake_ai` 的确定性沙盒回归测试与单能力手动试验，保持通用 JSON 结果树展示；
   - `/api/executions/*` 面向主库（或演示实例独立库）中的真实已定稿类型库、真实可用模型实例与持久化运行表提供业务能力，严格拒绝 `"state"`、`"step_script"`、`"fake_ai"`、`"prompt_version"`、`"root_params"` 与虚拟 `"fake-default"` 旁路，二者在内核层同源共用 `me.mzj.baton.lang.*`。
3. **后续阶段在 `/api/executions` 命名空间下的同路径演进**：
   - **步骤 `7.1`–`7.4`（动态类型与收敛）**：完成值类型定义、复合类型定义、动态链接 `D1`–`D3`、定义失败排查与递归收敛核验后，解除 `DYNAMIC_TYPE_NOT_SUPPORTED` 前置拦截，使含 `dynamic_slots` 的计划可直接在同一 `/start` 与 `/resume` 接口执行；
   - **步骤 `8.1`–`8.4`（多环节执行链、跨环节传递与新版本重跑）**：启用 `run_execution.upstream_execution_id`、入口依据参数跨环节绑定与 `L3` 输入相容性检查，支持影响范围判定的传递终点跨至上游环节（`8.2`），以及上游环节重新执行或按新版本重跑（`V8`）时自动将依赖旧上游输出的下游执行作废并写入 `superseded_by`，与现有执行元数据模型及作废保留机制无缝衔接。
