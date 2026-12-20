# 类型库接口设计

> 日期：2026-12-14
> 依据：《元逻辑》（版本见 `AGENTS.md` 第 5 节）；测试能力与语义 `docs/tests/README.md` 第三节第 5、6 小节；库表设计 `docs/design/db-schema.md`；导入导出设计 `docs/design/import-export.md`；页面设计 `docs/design/type-library-pages.md`
> 对应计划：`docs/implementation-plan-v13.md` 第四节第 2.6、2.7、2.8、2.9a、2.9b 步

---

## 一、运行前提与通用约定

1. **单实例与全部操作串行**：
   - Baton 服务以**单实例**方式部署运行。
   - 类型库的 8 个只读查询与导出接口、全部写操作（新建设计、放弃设计、新建草稿、保存草稿、删除草稿、定稿、标为不再推荐、删除版本、导入确认）以及回滚预演/核验（草稿保存前核验、级联预演、导入预览），在服务层共用同一把进程内公平锁（`libraryLock`）串行执行：**写操作与预演/核验拿到锁之后才从数据源获取连接开启数据库事务，数据库事务提交或回滚并关闭连接之后才释放锁；只读查询与导出同样在锁内获取连接执行读取，全部查询语句读完并关闭连接之后才释放锁**（避免跨多条语句读取类型总表、单类型详情、设计详情、导出设计包或版本列表时读到并发改写、删除草稿的中间状态）。
   - 语言与存储内核（`me.mzj.baton.lang.*`）保持纯 Java / JDBC 实现，零 Spring 依赖。
2. **基础路径与鉴权**：
   - 所有接口统一挂载在 `/api/type-library` 下，与已改为只读的旧概念模块（`/api/concepts` 与只读导出 `/api/concept-io/export`，计划 2.10 已关闭写接口与 `ai-pack`，留到 9.1 下线）并行。
   - 沿用 `/api/*` 统一鉴权（配置 `baton.security.api-token` 时须携带 `X-Baton-Token` 或 `Authorization: Bearer <token>`，未通过返回 `401`）与 `X-Request-Id` 请求追踪日志。
3. **路径与参数位置**：
   - 类型全名含 `/`（如 `def/goal/effect`、`def/goal/effect@1`），设计名称为任意纯文本（可含 `/`、空格或符号），**一律不放进 URL 路径段**（避免容器拒绝路径中转义过的 `%2F`）。
   - 只读查询使用 `GET` 查询参数；写操作与预演使用 `POST` / `PUT` 的 UTF-8 JSON 请求体（`Content-Type: application/json`）。
4. **严格 JSON 与未知键（含测试专用 `state` 键）拦截**：
   - 写操作与预演的请求体直接按严格 UTF-8 解码并经严格 JSON 解析（拒绝空请求体、非法 UTF-8、UTF-8 BOM `U+FEFF`、同一对象内重复键、根元素后多余内容），违反时报 `400 FORMAT_STRUCTURE_INVALID`。
   - **禁止传入测试专用的 `"state"` 键及其他多余键**：
     - `create_design`、`create_draft`、`save_draft`（另允许可选 `"expected_text"`）、`drafts/verify`、`import_preview`、`import` 按四步格式检查：顶层不是非空 JSON 对象或字段值为 `null` / 空对象 `{}` / 空数组 `[]` 报 `400 FORMAT_STRUCTURE_INVALID`（`import` 的 `preview` 例外：只要求是 JSON 对象，允许空对象 `{}` 或任意内部键值）；出现 `"state"` 等未知键报 `400 FORMAT_KEY_UNKNOWN`。
     - 另外六个操作（`abandon_design` 允许 `design` 与可选 `expected_drafts`；`delete_draft` 允许 `design`、`identifier` 与可选 `expected_text`；`finalize` 允许 `design` 与可选 `expected`；`preview` 允许 `design` 与可选 `include_concepts`；`deprecate`、`delete_version` 允许 `name`）先在接口层核对请求体：顶层不是 JSON 对象报 `400 FORMAT_STRUCTURE_INVALID`；顶层含有本操作允许键以外的任何键（包括 `"state"`）报 `400 FORMAT_KEY_UNKNOWN`；缺少业务目标键或目标键值不是字符串时，保持与 `README.md` 三、6 一致的语义（报 `404 DESIGN_NOT_FOUND` 或 `400 TYPE_INVALID`）。
5. **成功响应与能力同形**：
   - 成功时一律返回 `HTTP 200`（JSON 接口为 `application/json;charset=UTF-8`，`ai-pack` 为 `text/plain;charset=UTF-8`）。
   - 设计、版本与导入操作的 `200` 响应体与 `docs/tests/README.md` 第三节第 6 小节各能力的 `ok` 结果完全同形（导出默认下载模式直接输出 `ok.package` 的规范写法正文，传 `include_references=true` 时返回完整 `{package, references}`）；`GET /api/type-library/lookup` 的 `200` 响应体与第三节第 5 小节 `db.lookup` 的 `ok` 结果完全同形。
   - **定稿、级联预演、导入预览与草稿保存前核验的静态检查未通过不算 HTTP 报错**：当草稿存在静态检查错误（S 规则、V3、V6）时，库状态保持不变，定稿与级联预演照常返回 `HTTP 200` 与 `{"finalized": false, "errors": [...]}`，导入预览照常返回 `HTTP 200` 与 `{"valid": false, "errors": [...]}`，草稿保存前核验照常返回 `HTTP 200` 与 `check_result.passed = false`。
6. **破坏性操作与定稿确认依据防覆盖原则（接口层规则，计划 2.9a、2.9b）**：
   - 凡是“用户确认后才执行”的破坏性写操作或基于预演确认的定稿操作，请求可携带用户确认时在页面上看到的依据，服务端在 `libraryLock` 与写事务内先与当前库状态核对，不一致即拒绝并回滚，库状态不变：
     - 保存草稿（`PUT /api/type-library/drafts`）：可选 `expected_text`（加载时的已保存草稿规范文本），不一致报 `409 DRAFT_CHANGED`；
     - 删除草稿（`POST /api/type-library/drafts/delete`）：可选 `expected_text`（确认删除时看到的该草稿规范文本），不一致报 `409 DRAFT_CHANGED`；
     - 放弃设计（`POST /api/type-library/designs/abandon`）：可选 `expected_drafts`（确认框列出的草稿全名数组，按设计内顺序），不一致报 `409 DESIGN_CHANGED`；
     - 预演后确认定稿（`POST /api/type-library/designs/finalize`）：可选 `expected`（预演时设计内各概念按设计内顺序的 `{identifier, canonical_text, version, check_passed}` 清单），与当前草稿清单、规范文本、静态检查通过结论或定稿实际新版本号任一不一致（**级联结果不参与比对**）报 `409 FINALIZE_PREVIEW_STALE`。
   - 为保持与 `docs/tests/README.md` 第三节第 6 小节能力输入同形，上述依据字段在接口协议上为可选，但前端编辑页面每次发起这几类确认操作时**一律必传**（其中“不预演直接定稿”不传 `expected`）；上述规则与错误码属于服务接口层（`me.mzj.baton.typelibrary`），不改动 `me.mzj.baton.lang.*`。

---

## 二、报错格式与 HTTP 状态码映射

### 1. 业务错误响应体

所有类型库业务错误统一返回两个字段的 JSON 对象：

```json
{
  "error": "DRAFT_ALREADY_EXISTS",
  "message": "该类型已有草稿: def/a/item"
}
```

### 2. 错误码与 HTTP 状态码对照表

按错误性质分为三类：**格式与写法不对为 `400`**，**找不到为 `404`**，**与现状冲突为 `409`**：

| 错误码 | HTTP 状态码 | 分类 | 说明 |
|---|---:|---|---|
| `FORMAT_STRUCTURE_INVALID` | `400` | 格式与写法不对 | 请求体不是合法 UTF-8 / 严格 JSON（含空体、BOM、重复键、尾部多余内容），或对象/数组结构不合规范 |
| `FORMAT_KEY_MISSING` | `400` | 格式与写法不对 | 请求体或类型条目缺少必填键 |
| `FORMAT_KEY_UNKNOWN` | `400` | 格式与写法不对 | 请求体或类型条目包含未知键（含测试专用的 `"state"` 键） |
| `FORMAT_VALUE_INVALID` | `400` | 格式与写法不对 | 字段取值或查询筛选参数不合规范 |
| `FORMAT_UNSUPPORTED` | `400` | 格式与写法不对 | 不支持的交换格式、语言版本，或尝试导入 `"内置"` 包 |
| `TYPE_INVALID` | `400` | 格式与写法不对 | 类型名缺失、不是字符串、词法不合法、误传动态类型，或在不接受版本号处传了 `@版本` |
| `TYPE_BUILTIN` | `400` | 格式与写法不对 | 对 `def/core/…` 内置类型建草稿、改/删草稿、查版本列表、标为不再推荐或删版本（V10） |
| `NOT_FINALIZED` | `400` | 格式与写法不对 | 标为不再推荐或删除版本时传入了不带 `@版本` 的静态类型名 |
| `DESIGN_NAME_RESERVED` | `400` | 格式与写法不对 | 新建设计的名称以系统保留前缀 `"级联："` 开头 |
| `TYPE_NOT_FOUND` | `404` | 找不到 | 按名称查不到类型/草稿，或目标静态类型在库中尚无任何已定稿版本（仅有 `type_def` 空壳行不算已存在） |
| `VERSION_NOT_FOUND` | `404` | 找不到 | 指定的已定稿版本 `def/…@版本` 在库中不存在 |
| `DESIGN_NOT_FOUND` | `404` | 找不到 | 指定的设计名称在库中不存在（含对应操作缺少 `design` 或不是字符串） |
| `DRAFT_NOT_FOUND` | `404` | 找不到 | 指定设计内没有该类型的草稿 |
| `DESIGN_NAME_EXISTS` | `409` | 与现状冲突 | 新建设计与库中进行中、已定稿或已放弃的设计重名 |
| `DESIGN_NOT_OPEN` | `409` | 与现状冲突 | 目标设计处于 `"已定稿"` 或 `"已放弃"` 状态，不能增删改草稿、放弃或再次定稿/预演 |
| `DESIGN_EMPTY` | `409` | 与现状冲突 | 目标设计内没有任何草稿，不能定稿或预演 |
| `DRAFT_ALREADY_EXISTS` | `409` | 与现状冲突 | 同一类型在本设计或别的设计中已有草稿（V1，一个类型同一时间最多一份草稿） |
| `TYPE_ALREADY_EXISTS` | `409` | 与现状冲突 | 该类型在库中已有已定稿版本，新建草稿不能直接传 `entry`，须传 `identifier` 以最新版为底稿 |
| `VERSION_CANNOT_DELETE` | `409` | 与现状冲突 | 已定稿版本永久保留，一律不可删除（V9） |
| `REFERENCE_UNRESOLVED` | `409` | 与现状冲突 | 草稿引用的已定稿版本、内置类型或本类型字段/参数目标在当前库或本条目内无法解析 |
| `STORAGE_CONFLICT` | `409` | 与现状冲突 | 违反 `type-library.sql` 的唯一键、`chk_type_field_quantity` 或 `VARCHAR` 列宽上限 |
| `IMPORT_PREVIEW_STALE` | `409` | 与现状冲突 | 导入确认时重算未通过静态检查，或与请求携带的 `preview` 对象不严格相等 |
| `DRAFT_CHANGED` | `409` | 与现状冲突 | 保存或删除草稿时，库中当前已保存草稿的规范文本与请求携带的 `expected_text` 不一致（接口层防覆盖） |
| `DESIGN_CHANGED` | `409` | 与现状冲突 | 放弃设计时，设计当前持有的草稿全名清单（按设计内顺序）与请求携带的 `expected_drafts` 不一致（接口层防覆盖） |
| `FINALIZE_PREVIEW_STALE` | `409` | 与现状冲突 | 带预演依据定稿时，当前草稿清单、规范文本、静态检查结论或定稿所得新版本号与请求携带的 `expected` 不一致（级联结果不参与比对；接口层依据校验） |

非业务异常沿用全局 HTTP 协议处理：未通过令牌校验返回 `401`；HTTP 方法不支持返回 `405`；请求媒体类型不是 `application/json` 返回 `415`；底层数据库连接故障等 `DbAccessException` 记录 `ERROR` 日志并返回 `500`。

---

## 三、只读查询与导出接口

### 1. 按名称查找类型

- **方法与路径**：`GET /api/type-library/lookup`
- **对应能力**：`db.lookup`（`docs/tests/README.md` 第三节第 5 小节）
- **查询参数**：
  - `name`（必填）：类型名。支持内置类型（`def/core/text`）、带版本的已定稿静态类型（`def/goal/effect@1`，标为不再推荐的版本照常可见）、不带版本的草稿静态类型全名（`def/goal/effect`，须配合 `design`）。缺失时报 `400 TYPE_INVALID`。
  - `design`（可选）：设计名称。不带版本的静态类型草稿只在该进行中的设计内可见；未传 `design`、传了别的设计名或非进行中设计名，均返回 `404 TYPE_NOT_FOUND`。
- **200 返回**：
  - 内置类型：
    ```json
    {
      "status": "内置",
      "name": "文本"
    }
    ```
  - 进行中设计内的草稿：
    ```json
    {
      "status": "草稿",
      "design": "构件样例",
      "name": "目标"
    }
    ```
  - 已定稿版本：
    ```json
    {
      "status": "已定稿",
      "version": 1,
      "name": "目标",
      "deprecated": false
    }
    ```
- **可能错误码**：`TYPE_INVALID`（`400`）、`TYPE_NOT_FOUND`（`404`）。

### 2. 某个类型的全部已定稿版本

- **方法与路径**：`GET /api/type-library/versions`
- **查询参数**：
  - `identifier`（必填）：不带版本号的静态类型全名（如 `def/goal/effect`）。
- **200 返回**：按 `version` 从 `1` 升序返回该类型的全部已定稿版本条目。每个元素在 `docs/tests/README.md` 第三节第 5 小节“已定稿版本条目”（含 `version`、`upgrade_reason`、级联时的 `causes`、标为不再推荐时的 `deprecated: true` 及按外键完整还原的定义内容）基础上，紧接 `version` 之后增加 `"finalized_at"` 字段：按数据库 `type_version.finalized_at`（`DATETIME`）中存储的字面时间原样格式化为 `"yyyy-MM-dd'T'HH:mm:ss"`（精确到秒，**不做任何时区换算**）：
  ```json
  {
    "identifier": "def/goal/effect",
    "versions": [
      {
        "identifier": "def/goal/effect",
        "version": 1,
        "finalized_at": "2026-12-14T16:00:00",
        "upgrade_reason": "自身修改",
        "name": "效果",
        "sentence": "{x}。",
        "fields": [
          {
            "identifier": "x",
            "name": "说明项",
            "quantity": "必填",
            "type": "def/core/text"
          }
        ]
      }
    ]
  }
  ```
- **可能错误码**：
  - `TYPE_INVALID`（`400`）：缺少 `identifier`，或不是不带版本的合法静态类型全名（含带 `@版本`、动态类型）；
  - `TYPE_BUILTIN`（`400`）：传入 `def/core/…` 内置类型（内置类型没有版本号，V10）；
  - `TYPE_NOT_FOUND`（`404`）：库中该静态类型尚无任何已定稿版本（含从未出现、仅有 `type_def` 或仅有未定稿草稿）。

### 3. 设计列表

- **方法与路径**：`GET /api/type-library/designs`
- **查询参数**：
  - `status`（可选）：按中文状态筛选，允许值为 `"进行中"`、`"已定稿"`、`"已放弃"`；不传或为空字符串时返回全部设计。设计按创建先后（`type_design.id ASC`）排列。
- **200 返回**：
  ```json
  {
    "designs": [
      {
        "name": "构件样例",
        "description": "覆盖全部语言构件的样例设计",
        "status": "进行中",
        "draft_count": 12
      }
    ]
  }
  ```
  （`description` 为空时不写该键；`draft_count` 为该设计当前持有的草稿份数，已定稿与已放弃设计恒为 `0`。）
- **可能错误码**：`FORMAT_VALUE_INVALID`（`400`，`status` 非空但不是 `"进行中"` / `"已定稿"` / `"已放弃"` 之一）。

### 4. 某个设计的详情（状态和草稿）

- **方法与路径**：`GET /api/type-library/designs/detail`
- **查询参数**：
  - `name`（必填）：设计名称。
- **200 返回**：返回设计的状态、说明、按设计内顺序（`package_seq ASC`）排列的全部草稿定义，以及（若含级联失败生成的草稿）各草稿预记的 `cascade_causes`：
  ```json
  {
    "design": {
      "name": "级联：甲",
      "status": "进行中",
      "types": [
        {
          "identifier": "def/a/top",
          "name": "上层",
          "sentence": "{x}。",
          "fields": [
            {
              "identifier": "x",
              "name": "下层",
              "quantity": "必填",
              "type": "def/a/low@2"
            }
          ]
        }
      ],
      "cascade_causes": {
        "def/a/top": ["def/a/low@2"]
      }
    }
  }
  ```
  （`description` 为空时不写；`types` 无草稿时为空数组 `[]`；`cascade_causes` 仅当存在级联原因时写出。）
- **可能错误码**：`DESIGN_NOT_FOUND`（`404`，缺少 `name` 或该设计不存在）。

### 5. 导出设计包

- **方法与路径**：`GET /api/type-library/designs/export`
- **对应能力**：`library.export`（`docs/tests/README.md` 第三节第 6 小节、`docs/design/import-export.md` 第二节）
- **查询参数**：
  - `name`（必填）：目标设计名称（须为进行中且至少含一份草稿，含进行中的级联设计）。
  - `include_references`（可选）：`"true"` 或 `"false"`，默认 `"false"`。
- **200 返回**：
  - **默认文件下载模式**（未传 `include_references`、为空或 `"false"`）：
    - `Content-Type: application/json;charset=UTF-8`
    - `Content-Disposition: attachment; filename="..."; filename*=UTF-8''baton-design-<设计名>.json`
    - 响应正文直接为该设计的 `baton-types/2` 规范设计包 JSON 文本（`language_version` 恒写当前规范版本 `"9.15"`，2 空格缩进、末尾单个 LF），与 `library.export` 能力结果中 `ok.package` 的规范写法**逐字节完全相同**，可直接作为文件保存并原样导入。
  - **带外部参考信封模式**（`include_references=true`）：
    - `Content-Type: application/json;charset=UTF-8`（无 `attachment` 下载头）
    - 响应体与 `library.export` 的 `ok` 结果完全同形（`references` 按全名升序列出草稿直接引用、本设计无草稿且已有定稿版本的外部类型最新定稿版本，不含审计字段）：
      ```json
      {
        "package": {
          "format": "baton-types/2",
          "language_version": "9.15",
          "package": "设计",
          "design": { "name": "订单设计" },
          "types": [ ... ]
        },
        "references": [
          {
            "identifier": "def/ext/base",
            "version": 2,
            "name": "底座",
            "sentence": "{v}。",
            "fields": [ ... ]
          }
        ]
      }
      ```
- **可能错误码**：`FORMAT_VALUE_INVALID`（`400`，`include_references` 不是 `"true"` / `"false"`）、`DESIGN_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DESIGN_EMPTY`（`409`）。

### 6. 导出外部模型协作包（`ai-pack`）

- **方法与路径**：`GET /api/type-library/designs/ai-pack`
- **查询参数**：
  - `name`（必填）：目标设计名称（拒绝条件同 `GET /api/type-library/designs/export`）。
- **200 返回**：`Content-Type: text/plain;charset=UTF-8`，正文按 `docs/design/import-export.md` 第三节第 2 小节依次拼装四部分：说明文字（`ai-instructions.txt`）→ 当前设计包 `json` 代码块 → 只读外部类型最新已定稿版本参考代码块（无外部参考时输出空参考提示句）→ 末尾 `我的要求：（在这里写下你想让 AI 做什么）`。
- **可能错误码**：`DESIGN_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DESIGN_EMPTY`（`409`）（业务报错时照常返回 `application/json` 的 `{"error", "message"}`）。

### 7. 类型总表

- **方法与路径**：`GET /api/type-library/types`
- **查询参数**：无（按全名、名称、描述与类别的过滤在前端完成）。
- **收录范围与顺序**：
  - 收录：有已定稿版本的静态类型（类别 `"已定稿"`，不论是否同时有草稿）、无已定稿版本但有进行中草稿的静态类型（类别 `"只有草稿"`）、14 个内置类型（类别 `"内置"`）；排除仅有 `type_def` 行、既无已定稿版本也无进行中草稿的空壳全名。
  - 排序：静态类型在前，按 `identifier` 字典序升序；内置类型在后，按内置包 `package_seq` 升序（1..14）。
- **200 返回**（字段顺序固定为 `identifier`、`name`、`description?`、`category`、`latest_version?`、`has_draft`、`draft_design?`、`deprecated`、`outdated`）：
  ```json
  {
    "types": [
      {
        "identifier": "def/goal/effect",
        "name": "效果",
        "description": "可观察的变化",
        "category": "已定稿",
        "latest_version": 2,
        "has_draft": true,
        "draft_design": "目标二期",
        "deprecated": false,
        "outdated": true
      },
      {
        "identifier": "def/goal/new_item",
        "name": "新条目",
        "category": "只有草稿",
        "has_draft": true,
        "draft_design": "目标二期",
        "deprecated": false,
        "outdated": false
      },
      {
        "identifier": "def/core/text",
        "name": "文本",
        "description": "无序，不可枚举",
        "category": "内置",
        "has_draft": false,
        "deprecated": false,
        "outdated": false
      }
    ]
  }
  ```
  - `name` 与 `description`：`"内置"` 取内置类型；`"已定稿"` 取最新已定稿版本；`"只有草稿"` 取草稿（无描述时不写 `description`）。
  - `latest_version`：仅 `category == "已定稿"` 时写出。
  - `draft_design`：仅 `has_draft == true` 时写出，为草稿所在的进行中设计名称。
  - `deprecated`：仅 `category == "已定稿"` 且最新定稿版本标为不再推荐时为 `true`，其余为 `false`。
  - `outdated`：仅 `category == "已定稿"` 且最新定稿版本在 V2 范围内记下的版本号有低于对应类型当前最新定稿版本的为 `true`，其余为 `false`。
- **可能错误码**：无业务参数错误码。

### 8. 单类型详情

- **方法与路径**：`GET /api/type-library/types/detail`
- **查询参数**（V1 保证一个类型同一时间最多只有一份草稿）：
  - `name`（必填）：内置类型 `def/core/…`、不带版本的静态类型 `def/ns/t`、或带版本号的静态类型 `def/ns/t@k`。
  - `view`（可选）：省略/空串，或 `"draft"`。
    - `name` 为不带版本静态类型且未传 `view`：有已定稿版本时默认选中最新已定稿版本；只有草稿时默认选中草稿。
    - `name` 为不带版本静态类型且 `view=draft`：选中该类型的进行中草稿。
    - `name` 为带版本静态类型 `def/ns/t@k`：选中已定稿版本 `@k`（不能同时传 `view=draft`）。
    - `name` 为内置类型 `def/core/…`：选中该内置类型（同时支持 7 个内置值类型与 7 个内置复合类型；不能传 `view=draft`）。
- **200 返回**（顶层字段顺序固定为 `identifier`、`category`、`builtin_kind?`、`latest_version?`、`versions`、`draft?`、`selected`、`definition`、`canonical_text?`、`sentence_display?`、`sentence_display_error?`、`dependencies`、`dependents`、`check_result?`）：
  ```json
  {
    "identifier": "def/goal/effect",
    "category": "已定稿",
    "latest_version": 2,
    "versions": [1, 2],
    "draft": {
      "design": "目标二期",
      "cascade_causes": ["def/goal/indicator@2"]
    },
    "selected": {
      "kind": "草稿",
      "design": "目标二期",
      "cascade_causes": ["def/goal/indicator@2"]
    },
    "definition": {
      "identifier": "def/goal/effect",
      "name": "效果",
      "sentence": "从{current}到{expected}的变化。",
      "fields": [ ... ]
    },
    "canonical_text": "{\n  \"identifier\": \"def/goal/effect\",\n  \"name\": \"效果\",\n  ...\n}\n",
    "sentence_display": "从{现状}到{期望}的变化。",
    "dependencies": [
      {
        "target": "def/goal/indicator@1",
        "identifier": "def/goal/indicator",
        "version": 1,
        "name": "指标",
        "latest_version": 2,
        "outdated": true,
        "exists": true,
        "has_draft": false
      }
    ],
    "dependents": {
      "finalized": [
        {
          "identifier": "def/goal/goal",
          "name": "目标",
          "latest_version": 1,
          "referenced_version": 1,
          "outdated": true
        }
      ],
      "drafts": [
        {
          "identifier": "def/goal/plan",
          "name": "计划",
          "design": "计划设计"
        }
      ]
    },
    "check_result": {
      "passed": false,
      "errors": [
        { "rule": "V3", "at": "def/goal/effect#indicator" }
      ],
      "other_draft_error_count": 0
    }
  }
  ```
  - `selected`：
    - 内置类型：`{"kind": "内置"}`；
    - 已定稿版本：`{"kind": "已定稿", "version": 1, "finalized_at": "2026-12-14T16:00:00", "upgrade_reason": "自身修改" | "级联", "causes"?: [...], "deprecated": false, "outdated": true}`（`finalized_at` 按库内存储的 `DATETIME` 原样输出 `yyyy-MM-dd'T'HH:mm:ss`，不做时区换算）；
    - 草稿：`{"kind": "草稿", "design": "…", "cascade_causes"?: [...]}`。
  - `definition`：内置值类型为 `{identifier, name, description?}`；内置复合类型、已定稿版本与草稿与 `baton-types/2` 类型条目完全同形。
  - `canonical_text`：仅 `selected.kind == "草稿"` 时写出，由服务端 `TypePackageWriter.writeTypeEntry` 生成的草稿条目规范 JSON 文本（2 空格缩进、附录 A 键序、末尾单个 LF），供前端编辑页作为加载基线 `expected_text` 以及保存成功后从服务端读回逐字核对。
  - `sentence_display` / `sentence_display_error`：复合类型复用 `syntax.template_display`；草稿定义句不合句法或有未知槽位时照常返回详情，省略 `sentence_display` 并写出 `"sentence_display_error"`（`"TEMPLATE_INVALID"` 或 `"SLOT_UNKNOWN"`）。
  - `dependencies`：所选版本或草稿在 V2 范围内引用的静态类型（不列内置类型与动态类型），按 `(identifier ASC, version ASC NULLS FIRST)` 去重排序；`outdated` 表示写出的版本号低于被引用类型当前最新已定稿版本；`exists` 表示被引用类型是否在总表中存在（`false` 为仅登记了 `type_def` 尚未建草稿）；`has_draft` 表示被引用类型当前是否有进行中草稿。内置类型恒为 `[]`。
  - `dependents`：
    - `finalized`（按 `identifier` 升序）：所有最新定稿版本中 V2 记下的引用包含本类型的已定稿静态类型（对应本类型出新版本时级联范围的直接一层），`outdated` 指 `referenced_version < 本类型当前最新定稿版本`；
    - `drafts`（按 `identifier` 升序）：各进行中设计里 V2 范围内引用了本类型的草稿（带版本或不带版本都算）。
    - 内置类型两组均为 `[]`。
  - `check_result`：仅 `selected.kind == "草稿"` 时写出。在只读连接上对草稿所在设计执行定稿第 1 步静态检查（`readDesignPackageAsCurrentVersion` + `StaticChecker.checkDesignPackage`，目录用 `withoutDrafts`），不写库、不调用预演；`errors` 为位置落在本草稿上的问题，`other_draft_error_count` 为同设计其他草稿的问题条数，`passed` 为整个设计 0 静态问题。
- **可能错误码**：
  - `TYPE_INVALID`（`400`）：缺少 `name`、`name` 为空、词法不合法或为动态类型 `{…}`；
  - `FORMAT_VALUE_INVALID`（`400`）：`view` 非空且不等于 `"draft"`，或 `name` 带 `@版本` 同时传了 `view=draft`；
  - `TYPE_BUILTIN`（`400`）：`name` 为内置类型 `def/core/…` 同时传了 `view=draft`；
  - `TYPE_NOT_FOUND`（`404`）：不带版本的 `name` 在库中不存在（含仅有 `type_def` 空壳行）；
  - `VERSION_NOT_FOUND`（`404`）：`name` 带 `@版本`，但指定的已定稿版本不存在；
  - `DRAFT_NOT_FOUND`（`404`）：`name` 为不带版本静态类型且 `view=draft`，该类型已有已定稿版本但当前没有进行中草稿。

---

## 四、设计、版本与导入操作接口

以下 12 个接口全部接收 `Content-Type: application/json` 的 UTF-8 JSON 请求体，禁止夹带 `"state"` 等未知键，与只读查询及导出接口共用同一把进程内公平锁（`libraryLock`）串行执行。

### 1. 新建设计

- **方法与路径**：`POST /api/type-library/designs`
- **对应能力**：`library.create_design`
- **请求体**：
  ```json
  {
    "name": "目标拆解",
    "description": "可选的设计说明"
  }
  ```
- **200 返回**：
  ```json
  {
    "design": {
      "name": "目标拆解",
      "description": "可选的设计说明",
      "status": "进行中"
    }
  }
  ```
  （未传 `description` 时返回对象中不写 `"description"`。）
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`DESIGN_NAME_RESERVED`（`400`）、`DESIGN_NAME_EXISTS`（`409`）、`STORAGE_CONFLICT`（`409`）。

### 2. 放弃设计

- **方法与路径**：`POST /api/type-library/designs/abandon`
- **对应能力**：`library.abandon_design`（带接口层可选防覆盖依据 `expected_drafts`）
- **请求体**：
  ```json
  {
    "design": "目标拆解",
    "expected_drafts": ["def/goal/item", "def/goal/effect"]
  }
  ```
  - `expected_drafts`（接口层可选，前端编辑页**必传**）：用户在放弃确认框里看到的该设计当前草稿全名数组，**顺序与设计内顺序（`package_seq ASC`，即 `GET /api/type-library/designs/detail` 返回的 `design.types[*].identifier` 顺序）一致**；确认放弃无草稿的空设计时传空数组 `[]`。
  - `expected_drafts` 格式与比对规则：
    - 值为 `null`、不是 JSON 数组、或数组元素含 `null` → `400 FORMAT_STRUCTURE_INVALID`（允许空数组 `[]`）；
    - 数组元素不是 JSON 字符串、为空或全为空白、不是不带版本号的合法静态类型全名（如含 `@版本`、`def/core/…` 内置类型、动态类型或非法标识符）、或数组内出现重复全名 → `400 FORMAT_VALUE_INVALID`；
    - 锁内写事务检查先后：`404 DESIGN_NOT_FOUND` → `409 DESIGN_NOT_OPEN` → 若携带 `expected_drafts`，按 `package_seq ASC` 读取设计当前草稿全名清单与 `expected_drafts` 逐项比较，不一致立即回滚并报 `409 DESIGN_CHANGED`。
- **200 返回**（`deleted_drafts` 按类型全名字典序排列）：
  ```json
  {
    "design": "目标拆解",
    "status": "已放弃",
    "deleted_drafts": ["def/goal/effect", "def/goal/item"]
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`DESIGN_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DESIGN_CHANGED`（`409`）。

### 3. 新建草稿

- **方法与路径**：`POST /api/type-library/drafts`
- **对应能力**：`library.create_draft`
- **请求体**（`identifier` 与 `entry` 必须且只能写一个）：
  - 已有已定稿版本的类型（取最新已定稿版本为底稿）：
    ```json
    {
      "design": "设计二",
      "identifier": "def/goal/effect"
    }
    ```
  - 全新类型（此前没有任何已定稿版本）：
    ```json
    {
      "design": "设计一",
      "entry": {
        "identifier": "def/goal/effect",
        "name": "效果",
        "sentence": "{x}。",
        "fields": [
          {
            "identifier": "x",
            "name": "说明项",
            "quantity": "必填",
            "type": "def/core/text"
          }
        ]
      }
    }
    ```
- **200 返回**：
  ```json
  {
    "design": "设计一",
    "entry": {
      "identifier": "def/goal/effect",
      "name": "效果",
      "sentence": "{x}。",
      "fields": [ ... ]
    }
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`TYPE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`DESIGN_NOT_FOUND`（`404`）、`TYPE_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DRAFT_ALREADY_EXISTS`（`409`）、`TYPE_ALREADY_EXISTS`（`409`）、`REFERENCE_UNRESOLVED`（`409`）、`STORAGE_CONFLICT`（`409`）。

### 4. 保存草稿

- **方法与路径**：`PUT /api/type-library/drafts`
- **对应能力**：`library.save_draft`（带接口层可选防覆盖依据 `expected_text`）
- **请求体**：
  ```json
  {
    "design": "设计一",
    "entry": {
      "identifier": "def/goal/effect",
      "name": "效果（修订）",
      "sentence": "{x}。",
      "fields": [ ... ]
    },
    "expected_text": "{\n  \"identifier\": \"def/goal/effect\",\n  \"name\": \"效果\",\n  ...\n}\n"
  }
  ```
  - `expected_text`（接口层可选，前端编辑页**必传**）：加载该草稿（或上一次保存读回）时的服务端规范条目文本。
  - `expected_text` 格式与比对规则：
    - 值为 `null` → `400 FORMAT_STRUCTURE_INVALID`；
    - 值不是 JSON 字符串，或为空串 / 全为空白字符 → `400 FORMAT_VALUE_INVALID`（允许包含规范多行 JSON 的换行符 `\n`）；
    - 锁内写事务检查先后：`404 DESIGN_NOT_FOUND` → `409 DESIGN_NOT_OPEN` → `404 DRAFT_NOT_FOUND` → 若携带 `expected_text`，读出当前库中已保存草稿并用 `TypePackageWriter.writeTypeEntry` 生成规范文本，与 `expected_text` 逐字比较，不一致立即回滚并报 `409 DRAFT_CHANGED` → `409 REFERENCE_UNRESOLVED` → `409 STORAGE_CONFLICT`。
- **200 返回**：`{"design": "设计一", "entry": { ... }}`（保持该草稿在设计内的原顺序及级联原因）。
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`DESIGN_NOT_FOUND`（`404`）、`DRAFT_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DRAFT_CHANGED`（`409`）、`REFERENCE_UNRESOLVED`（`409`）、`STORAGE_CONFLICT`（`409`）。

### 5. 删除草稿

- **方法与路径**：`POST /api/type-library/drafts/delete`
- **对应能力**：`library.delete_draft`（带接口层可选防覆盖依据 `expected_text`）
- **请求体**：
  ```json
  {
    "design": "设计一",
    "identifier": "def/goal/effect",
    "expected_text": "{\n  \"identifier\": \"def/goal/effect\",\n  \"name\": \"效果\",\n  ...\n}\n"
  }
  ```
  - `expected_text`（接口层可选，前端编辑页**必传**）：用户打开删除确认框时看到的该草稿服务端规范条目文本。
  - `expected_text` 格式与比对规则：
    - 值为 `null` → `400 FORMAT_STRUCTURE_INVALID`；接着核对 `identifier`（`400 TYPE_INVALID` / `400 TYPE_BUILTIN`）；再核对 `expected_text` 必须是非空白 JSON 字符串（否则 `400 FORMAT_VALUE_INVALID`）；
    - 锁内写事务检查先后：`404 DESIGN_NOT_FOUND` → `409 DESIGN_NOT_OPEN` → `404 DRAFT_NOT_FOUND` → 若携带 `expected_text`，读出当前库中已保存草稿的规范文本与 `expected_text` 逐字比较，不一致立即回滚并报 `409 DRAFT_CHANGED`。
- **200 返回**：
  ```json
  {
    "design": "设计一",
    "deleted": "def/goal/effect"
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`TYPE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`DESIGN_NOT_FOUND`（`404`）、`DRAFT_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DRAFT_CHANGED`（`409`）。

### 6. 保存前只读核验草稿

- **方法与路径**：`POST /api/type-library/drafts/verify`
- **用途**：供编辑页面在新建或保存草稿前做无副作用核验。在 `libraryLock` 与回滚事务（`JdbcTransactions.executeAndRollback`）内，按 `POST /api/type-library/drafts` 或 `PUT /api/type-library/drafts` 的同一条路径假设写入一次并读回，再在同一事务连接上跑定稿第 1 步静态检查，最后无条件回滚，数据库状态绝不改变。
- **请求体**（顶层必填 `"mode"` 与 `"design"`，禁止任何未知键）：
  - 新建模式（`"mode": "create"`，`identifier` 与 `entry` 必须且只能写一个）：
    ```json
    {
      "mode": "create",
      "design": "设计一",
      "entry": {
        "identifier": "def/goal/new_item",
        "name": "新条目",
        "sentence": "{x}。",
        "fields": [
          { "identifier": "x", "name": "说明项", "quantity": "必填", "type": "def/core/text" }
        ]
      }
    }
    ```
    或以已定稿类型最新版为底稿：
    ```json
    {
      "mode": "create",
      "design": "设计二",
      "identifier": "def/goal/effect"
    }
    ```
  - 保存模式（`"mode": "save"`，必须提供 `"entry"` 且不能提供 `"identifier"`）：
    ```json
    {
      "mode": "save",
      "design": "设计一",
      "entry": {
        "identifier": "def/goal/effect",
        "name": "效果（修订）",
        "sentence": "{x}。",
        "fields": [ ... ]
      }
    }
    ```
- **200 返回**（顶层字段顺序固定为 `mode`、`design`、`entry`、`canonical_text`、`saved_canonical_text?`、`sentence_display?`、`sentence_display_error?`、`check_result`）：
  ```json
  {
    "mode": "save",
    "design": "设计一",
    "entry": {
      "identifier": "def/goal/effect",
      "name": "效果（修订）",
      "sentence": "{x}。",
      "fields": [ ... ]
    },
    "canonical_text": "{\n  \"identifier\": \"def/goal/effect\",\n  \"name\": \"效果（修订）\",\n  ...\n}\n",
    "saved_canonical_text": "{\n  \"identifier\": \"def/goal/effect\",\n  \"name\": \"效果\",\n  ...\n}\n",
    "sentence_display": "{说明项}。",
    "check_result": {
      "passed": true,
      "errors": [],
      "other_draft_error_count": 0
    }
  }
  ```
  - `canonical_text`：假设写入库表再读回后，由 `TypePackageWriter.writeTypeEntry` 写出的服务端规范条目文本。
  - `saved_canonical_text`：仅 `mode == "save"` 时写出，为假设写入前库中当前已保存草稿的规范条目文本；`mode == "create"` 时省略。
  - `sentence_display` / `sentence_display_error`：同 `GET /api/type-library/types/detail`。
  - `check_result`：与 `GET /api/type-library/types/detail` 的 `check_result` 完全同形（`passed`、`errors`、`other_draft_error_count`）。
- **可能错误码**：
  - `mode == "create"`：同 `POST /api/type-library/drafts`（另含 `mode` 缺失报 `400 FORMAT_KEY_MISSING`，`mode` 取值非法报 `400 FORMAT_VALUE_INVALID`）；
  - `mode == "save"`：同不带 `expected_text` 的 `PUT /api/type-library/drafts`（`mode == "save"` 缺 `entry` 或误传 `identifier` 报 `400 FORMAT_STRUCTURE_INVALID`）。

### 7. 定稿（含一律级联升级）

- **方法与路径**：`POST /api/type-library/designs/finalize`
- **对应能力**：`library.finalize`
- **请求体**：
  - 直接定稿（能力同形模式）：
    ```json
    {
      "design": "设计一"
    }
    ```
  - 带预演确认依据定稿（计划 2.9b，`expected` 可选）：
    ```json
    {
      "design": "设计一",
      "expected": [
        {
          "identifier": "def/a/item",
          "canonical_text": "{\n  \"identifier\": \"def/a/item\",\n  ...\n}\n",
          "version": 1,
          "check_passed": true
        }
      ]
    }
    ```
    - `expected` 为数组，元素须为 JSON 对象，仅允许且必填四个字段：`identifier`（不带版本号的静态类型全名，不可重复）、`canonical_text`（非空白字符串，取自预演中草稿自身的规范条目文本）、`version`（正整数，预演时该概念将成为的版本号）、`check_passed`（布尔值）。
    - **单一写事务校验规则（只核对本设计概念，不核对级联）**：携带 `expected` 时，在 `libraryLock` 与同一 `JdbcTransactions.write` 事务内：
      1) 核对设计存在且为进行中；
      2) 按设计内顺序（`package_seq` 升序）逐一核对 `expected` 中每项 `check_passed === true`、草稿全名顺序一致且当前已保存草稿的 `canonical_text` 与 `expected[*].canonical_text` 逐字一致；
      3) 在同一事务内执行 `DesignLibrary.finalizeDesign(conn, design)`；
      4) 若返回 `finalized: false`（例如期间外部类型出了新版本使 V3 不通过）或本设计各概念实际得到的新版本号与 `expected[*].version` 不一致，抛出 `FINALIZE_PREVIEW_STALE` 并整单回滚；
      5) `cascade` 与 `cascade_design` 仅作返回展示，**不参与 `expected` 比对**——仅上层状态变化导致级联结果变化时照常定稿成功。
- **200 返回**：
  - 未传 `expected` 且本设计静态检查（含 S 规则、V3、V6）不通过（整个设计不定稿，状态不变）：
    ```json
    {
      "finalized": false,
      "errors": [
        { "rule": "S12", "at": "def/a/item#x/字段校验1" }
      ]
    }
    ```
  - 本设计静态检查通过（按依赖顺序锁定版本并同一事务内执行一律级联升级）：
    ```json
    {
      "finalized": true,
      "versions": [ /* 本次新定稿版本条目 */ ],
      "cascade": [ /* 已升级 / 检查不通过 / 已有草稿 / 等待 */ ],
      "cascade_design": "级联：设计一"
    }
    ```
    （`"cascade_design"` 仅在 `cascade` 中至少有一项为 `"检查不通过"` 时写出。）
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`DESIGN_NOT_FOUND`（`404`）、`DESIGN_NOT_OPEN`（`409`）、`DESIGN_EMPTY`（`409`）、`STORAGE_CONFLICT`（`409`）、`FINALIZE_PREVIEW_STALE`（`409`）。

### 8. 级联预演（含可选按概念详细视图）

- **方法与路径**：`POST /api/type-library/designs/preview`
- **对应能力**：`library.preview`
- **请求体**：
  - 默认模式（能力同形）：`{"design": "设计一"}`（`include_concepts` 省略或 `false`）；
  - 按概念审阅模式（计划 2.9b 页面用）：`{"design": "设计一", "include_concepts": true}`。
- **200 返回**：在同一把公平锁内的回滚事务中执行定稿推演，末尾无条件回滚，不修改任何库表状态：
  - `include_concepts` 省略或为 `false` 时，返回体与 `POST /api/type-library/designs/finalize` 完全相同；
  - `include_concepts` 为 `true` 时，在原有返回字段（`finalized`、通过时的 `versions`/`cascade`/`cascade_design` 或不通过时的 `errors`）之外，增加 `design` 与按设计内顺序（`package_seq` 升序）排列的 `concepts[*]`：
    - `identifier`、`name`、`target_version`（预演完成后将成为的版本号）；
    - `canonical_text`（预演前该草稿在库中的规范条目文本，页面确认定稿时直接写入 `expected[*].canonical_text`）；
    - `check_result`：`{"passed": true|false, "errors": [{"rule", "at"}, ...], "other_draft_error_count": 0}`（与 2.8/2.9a `check_result` 同形，含归属本概念的报错及同设计其他草稿报错计数）；
    - `definition`：结构化定义条目（若整设计通过则已按 V2 锁定本设计内部引用及外部最新定稿版本；若不通过则为当前草稿定义）；
    - `sentence_display` / `sentence_display_error`：定义句按字段名显示；
    - `referenced_types[*]`：`{"target", "identifier", "version", "name", "in_design"}`（本概念 V2 范围内引用的其他静态类型，只含全名与版本，不含其内部结构）；
    - `dynamic_fields[*]`：由语言层 `StaticChecker.inspectDesignDynamicFields` 按 S16 只读解析的动态字段列表，每项含 `field_identifier`、`field_raw_index`、`path`、`path_segments`、`kind`（`VALUE_DEF` / `COMPOSITE_DEF` / `INVALID` / `INDETERMINATE`）、`runtime_check`（合法来源时为 `true`）、`kind_label`（`"值类型定义"` / `"复合类型定义"`）、`source_owner`、`source_owner_version`、`source_field`。
- **可能错误码**：同未传 `expected` 的 `POST /api/type-library/designs/finalize`；`include_concepts` 为 `null` 报 `400 FORMAT_STRUCTURE_INVALID`，非布尔值报 `400 FORMAT_VALUE_INVALID`。

### 9. 标为不再推荐

- **方法与路径**：`POST /api/type-library/versions/deprecate`
- **对应能力**：`library.deprecate`
- **请求体**：
  ```json
  {
    "name": "def/goal/effect@1"
  }
  ```
- **200 返回**：
  ```json
  {
    "name": "def/goal/effect@1",
    "deprecated": true
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`TYPE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`NOT_FINALIZED`（`400`）、`VERSION_NOT_FOUND`（`404`）。

### 10. 删除版本（按 V9 一律拒绝）

- **方法与路径**：`POST /api/type-library/versions/delete`
- **对应能力**：`library.delete_version`
- **请求体**：
  ```json
  {
    "name": "def/goal/effect@1"
  }
  ```
- **返回**：已定稿版本永久保留（规范 V9），目标版本存在时一律返回 `HTTP 409`：
  ```json
  {
    "error": "VERSION_CANNOT_DELETE",
    "message": "已定稿版本不可删除（V9）: def/goal/effect@1"
  }
  ```
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`TYPE_INVALID`（`400`）、`TYPE_BUILTIN`（`400`）、`NOT_FINALIZED`（`400`）、`VERSION_NOT_FOUND`（`404`）、`VERSION_CANNOT_DELETE`（`409`）。

### 11. 导入预览

- **方法与路径**：`POST /api/type-library/designs/import/preview`
- **对应能力**：`library.import_preview`（`docs/design/import-export.md` 第四、五节）
- **请求体**（`package` 与 `text` 必须且只能写一个）：
  ```json
  {
    "text": "{\n  \"format\": \"baton-types/2\",\n  ...\n}\n"
  }
  ```
  或
  ```json
  {
    "package": {
      "format": "baton-types/2",
      "language_version": "9.15",
      "package": "设计",
      "design": { "name": "设计一", "description": "新的设计说明" },
      "types": [ ... ]
    }
  }
  ```
- **200 返回**（在锁内事务中真实套用并跑定稿级静态检查，末尾无条件回滚，库状态不变）：
  - 套用后静态检查（S 规则、V3、V6）不通过：
    ```json
    {
      "valid": false,
      "errors": [
        { "rule": "V3", "at": "def/a/use_old#it" }
      ]
    }
    ```
  - 套用后静态检查通过：
    ```json
    {
      "valid": true,
      "design": "设计一",
      "design_action": "替换",
      "description": "新的设计说明",
      "description_action": "更新",
      "types": [
        { "identifier": "def/a/keep_same", "action": "不变" },
        { "identifier": "def/a/keep_mod", "action": "修改" },
        { "identifier": "def/a/brand_new", "action": "新增" },
        { "identifier": "def/a/from_final", "action": "基于已定稿", "base_version": 2 },
        { "identifier": "def/a/removed", "action": "删除" }
      ]
    }
    ```
    （包内未写 `design.description` 时不输出 `"description"` 键。）
- **可能错误码**：`FORMAT_STRUCTURE_INVALID`（`400`）、`FORMAT_KEY_UNKNOWN`（`400`）、`FORMAT_KEY_MISSING`（`400`）、`FORMAT_VALUE_INVALID`（`400`）、`FORMAT_UNSUPPORTED`（`400`，含导入 `"内置"` 包）、`DESIGN_NAME_RESERVED`（`400`）、`DESIGN_NOT_OPEN`（`409`）、`DRAFT_ALREADY_EXISTS`（`409`）、`REFERENCE_UNRESOLVED`（`409`）、`STORAGE_CONFLICT`（`409`）。

### 12. 导入确认

- **方法与路径**：`POST /api/type-library/designs/import`
- **对应能力**：`library.import`（`docs/design/import-export.md` 第五、六节）
- **请求体**（`package` 与 `text` 二选一，必带 JSON 对象 `preview`）：
  ```json
  {
    "text": "{\n  \"format\": \"baton-types/2\",\n  ...\n}\n",
    "preview": {
      "valid": true,
      "design": "设计一",
      "design_action": "替换",
      "description": "新的设计说明",
      "description_action": "更新",
      "types": [ ... ]
    }
  }
  ```
- **200 返回**：在写事务内按与导入预览完全相同的路径重算得到 `actual`；仅当 `actual.valid === true` 且 `actual` 与请求携带的 `preview` 按 JSON 值严格相等时提交事务并返回 `actual`，其余一切情况（含重算 `actual.valid === false` 或 `preview` 不匹配）一律回滚事务并报 `409 IMPORT_PREVIEW_STALE`。
- **可能错误码**：同 `POST /api/type-library/designs/import/preview`，另加 `IMPORT_PREVIEW_STALE`（`409`）。

---

## 五、与后续步骤的边界与衔接

- **计划 2.8（只读页面，已落地）**：
  - 类型总表 `GET /api/type-library/types`、单类型详情 `GET /api/type-library/types/detail` 与版本历史 `GET /api/type-library/versions`（补 `finalized_at`）均已实现，页面目标 G1–G5 与区块 B1–B9 映射见 `docs/design/type-library-pages.md`。
- **计划 2.9a（设计与草稿编辑页面，已落地）**：
  - 保存前只读核验 `POST /api/type-library/drafts/verify`、草稿详情 `canonical_text` 以及三项破坏性操作确认依据防覆盖（`PUT /drafts` 与 `POST /drafts/delete` 的 `expected_text` → `409 DRAFT_CHANGED`、`POST /designs/abandon` 的 `expected_drafts` → `409 DESIGN_CHANGED`）均已在本步实现，页面目标 G6–G7 与区块 B10–B15 映射见 `docs/design/type-library-pages.md`。
- **计划 2.9b（定稿与外部模型协作，已落地）**：定稿 `POST /api/type-library/designs/finalize` 增加可选 `expected` 依据校验（`409 FINALIZE_PREVIEW_STALE`）、预演 `POST /api/type-library/designs/preview` 增加可选 `include_concepts` 按概念返回审阅数据（含动态结构 S16 只读解析），前端完成预演确认定稿、直接定稿二次确认、定稿报告（含级联记录）、导出与 `ai-pack`/导入（含单一 JSON 代码块提取与问题清单）以及版本标为不再推荐，页面目标 G8–G10 与区块 B16–B20 映射见 `docs/design/type-library-pages.md`。
- **计划 2.10（切换入口与旧模块只读，已落地）**：顶栏“概念定义”（`#concepts`）已切换指向新类型库（现有 `#type-library` 初次加载地址继续有效），旧概念模块改名为“旧概念（只读）”（`#legacy-concepts`）移至顶栏末尾；`GET /api/concept-io/ai-pack`、`POST /api/concept-io/import/preview`、`POST /api/concept-io/import` 由服务端直接返回 `410 LEGACY_CONCEPT_READ_ONLY`（错误体 `{code, error, status, path, requestId}`，`status` 为 `410`）拒绝，`/api/type-library/*` 保持零改动，详见 `docs/design/type-library-pages.md` 第十节。
