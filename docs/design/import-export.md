# 类型库导入导出与外部模型协作包（`baton-types/2`）

> 日期：2026-12-14
> 依据：《元逻辑》（版本见 `AGENTS.md` 第 5 节）、`docs/design/exchange-format.md`、`docs/design/db-schema.md`
> 对应计划：第 2.7 步（前置设计 `prep-2.7`）
>
> 结构：一、范围与原则 → 二、设计包导出 → 三、外部模型协作包（`ai-pack`）与说明文字 → 四、设计包导入：目标与替换语义 → 五、导入检查顺序与结果结构 → 六、先预览后确认与过期拦截 → 七、能力、错误码与 HTTP 状态码映射

---

## 一、范围与原则

1. **以设计为单位交换草稿**：交换格式为 `baton-types/2`（见 `docs/design/exchange-format.md`）。一份设计包对应类型库中**一个进行中设计内的全部草稿**；版本号、状态、定稿时间、变更说明、升级原因、不再推荐标记等类型库记录不进入交换格式。
2. **不另起第二套检查**：包格式读入完全复用 `TypePackageReader`（四步格式检查）；落库外键引用与表级约束完全复用存储层既有规则；套用后的语义校验完全复用定稿第 1 步（`readDesignPackage` + `StaticChecker.checkDesignPackage`，目录用 `withoutDrafts()`，覆盖全部 S 组规则、V3、V6）。
3. **先预览后确认，同一代码路径**：预览在数据库事务内真实套用并执行完整检查，事务末尾无条件回滚；确认走完全相同的代码路径，仅当重算结果为通过态（`valid: true`）且与请求携带的预览结果严格相等时才提交事务，否则回滚并报 `IMPORT_PREVIEW_STALE`。
4. **全有或全无**：整份设计包在单一事务内原子处理；任何一处格式、状态、引用、库表约束或静态检查不通过，整份操作不落库，类型库状态保持原样（包括不残留新建设计或自动补登的 `type_def`）。

---

## 二、设计包导出（`library.export`）

1. **导出对象**：一个状态为 `"进行中"`、且至少含有一份草稿的设计，导出为一份符合 `exchange-format.md` 第八节规范写法的 `baton-types/2` 设计包。进行中的级联设计（名称以 `"级联："` 开头）同样可以导出。
2. **拒绝条件**：
   - 设计不存在（或参数缺失、非字符串）→ `DESIGN_NOT_FOUND`；
   - 设计状态为 `"已定稿"` 或 `"已放弃"` → `DESIGN_NOT_OPEN`；
   - 设计处于 `"进行中"` 但没有任何草稿 → `DESIGN_EMPTY`。
3. **草稿顺序与语言版本**：
   - `types` 按草稿在设计内的顺序（`type_version.package_seq` 升序）排列；删除草稿留下的序号空缺不影响先后，新追加的草稿排在末尾；
   - `language_version` **一律写当前规范版本**（当前为 `"9.15"`），因为库里的草稿统一按当前规范检查；设计内各草稿行记录的历史 `language_version` 不一致时，导出照常成功并写出当前规范版本。
4. **外部参考列表（`references`）**：
   - 扫描本设计全部草稿中 V2 范围的静态类型引用：`params[*].type`、`fields[*].type`（排除 `ref_target` 与动态类型 `{…}`），以及 `field_checks`、`type_checks` 中 `form == "表达式"` 的句法树里的类型字面量（排除 `arguments`、自然语言校验文字及文本字面量双引号内的文字）；
   - 过滤条件：只取**本设计中没有它的草稿**、且在类型库中**已有定稿版本**的静态类型（排除 `def/core/*` 内置类型、排除本设计内已有草稿的类型、排除从未定稿过的外部类型；只看本设计草稿的**直接**引用，不递归展开外部已定稿版本自身的下层依赖）；
   - 版本取法与去重排序：不论草稿里写没写版本号、写的是旧版本还是最新版本，也不论同一类型在多处以多个版本被引用，**每个外部类型只列一条，一律取该类型当前的最新定稿版本**（因为 V3 要求设计外引用必须是最新定稿版本，参考列表即告知外部模型应使用的版本号），按类型全名（`identifier`）字典序升序排列；无符合条件的外部类型时为 `[]`；
   - 单条结构：`identifier`、`version`，其后按类型条目规范键序写定义正文（`name`、`description`?、`params`?、`sentence`、`fields`、`type_checks`?），**不含** `upgrade_reason`、`causes`、`deprecated` 等类型库审计字段。

---

## 三、外部模型协作包（`ai-pack`）与说明文字

### 1. 说明文字单源管理

- 原文件唯一位置：`docs/design/types/ai-instructions.txt`（2.7 构建时像 `builtin.json` 一样打包进类路径 `baton/types/ai-instructions.txt`，不设双源兜底）。
- 组成结构：
  1. **手写部分**：只写讨论流程与 JSON 输出约定，不复述任何 S 规则或 V 规则；
  2. **规范原文摘录**：由 `docs/design/types/tools/ai_instructions.py` 按章节标题从源文件原样截取——《元逻辑》一、5 字面量，三、1 总览（含写法表），四、1 机械规则（S1–S20，含 S12 的表）；以及 `exchange-format.md` 第四节、第五节。
- 规范或交换格式升级后，通过 `--write` 重新生成，并由 `--check` 机械核对摘录与源文件逐字一致：
  ```
  python3 docs/design/types/tools/ai_instructions.py docs/meta-logic-v9.16.md docs/design/exchange-format.md --check docs/design/types/ai-instructions.txt
  ```

### 2. `ai-pack` 三部分拼装格式

对一个可导出的设计（拒绝条件同第二节），`ai-pack` 输出 UTF-8 纯文本（LF 换行），依次由以下内容组成：

1. **说明文字**：`ai-instructions.txt` 原文（去掉末尾多余空行）；
2. **当前设计包**：
   ```
   当前设计包如下：

   ```json
   <按规范写法导出的设计包 JSON>
   ```
   ```
3. **只读外部参考**：
   - 当 `references` 非空时：
     ```
     以下为当前设计直接引用的外部类型最新已定稿版本（仅供只读参考，不要放进输出的设计包 JSON 中）：

     ```json
     <references 数组的规范 JSON>
     ```
     ```
   - 当 `references` 为空时：
     ```
     当前设计未直接引用已有定稿版本的外部类型（外部已定稿类型参考为空）。
     ```
4. **用户要求占位行**（末尾保留）：
   ```
   我的要求：（在这里写下你想让 AI 做什么）
   ```

---

## 四、设计包导入：目标与替换语义

### 1. 导入目标判定（由包内 `design.name` 决定）

| 库中同名设计现状 | 处理方式 |
|---|---|
| 没有同名设计 | **新建设计**：若 `design.name` 以 `"级联："` 开头，报 `DESIGN_NAME_RESERVED`；否则新建进行中的设计，按包内 `types` 顺序建立草稿 |
| 有同名设计，状态为 `"进行中"`（**含级联设计**） | **替换设计内容**：按下方第 2 小节原子替换该设计的说明与草稿 |
| 有同名设计，状态为 `"已定稿"` 或 `"已放弃"` | 拒绝导入，报 `DESIGN_NOT_OPEN` |

### 2. 替换的精确语义

导入完成后，目标设计的内容等于设计包的内容。其效果等同于在同一事务内依次执行以下操作，原子完成（全部成功或全部回滚）：

1. **设计说明**：说明不同就更新；包里未写 `design.description` 就清除原说明；相同则不动。
2. **删除缺席草稿**：目标设计原有、但包内 `types` 中没有的草稿，逐个删除（连同其级联原因记录一并删除，保留 `type_def`）。
3. **更新或保留已有草稿**：目标设计原有且包内也有的草稿，按规范写法逐字比较类型条目：
   - 内容不同的，按 `save_draft` 保存为包里的内容（保持原 `package_seq`、原 `upgrade_reason` 与 `type_version_cause` 级联原因记录不变）；
   - 内容相同的不改写定义子表与级联原因（仅在库表原行历史 `language_version` 非当前版本时同步为当前版本）。
4. **追加新增草稿**：包里有、而目标设计里原本没有的类型，按它们在包内 `types` 中的先后顺序依次新建草稿，排在保留下来的已有草稿后面（保留下来的草稿保持原顺序不变）：
   - 若该类型在库中**没有任何已定稿版本**（全新类型）：按新类型新建草稿；
   - 若该类型在库中**已有定稿版本**：允许进包，效果等同于“以该类型最新定稿版本为底稿新建草稿，再保存为包里的内容”（无级联原因，预览中与全新类型区分开并标明底稿版本号 `base_version`）。
5. **跨设计草稿唯一性（V1）**：包内任一类型若在**其他进行中设计**里已有草稿，拒绝导入，报 `DRAFT_ALREADY_EXISTS`。
6. **草稿语言版本**：接受 `9.x` 中不高于当前版本（如 `9.0`～`9.15`）的设计包；导入成功后，设计内草稿的 `language_version` 一律记为当前规范版本（`"9.15"`）。

---

## 五、导入检查顺序与结果结构

### 1. 完整的五步检查顺序（`library.import_preview` 与 `library.import` 共用）

前 4 步每一层对整个输入查完再进入下一层，只报最先查到的第一处错误码；第 5 步静态检查不通过时返回全部问题清单：

1. **请求外层检查（`FORMAT_*`）**：
   - 请求体须为严格 UTF-8 与严格合法 JSON（拒绝空体、UTF-8 BOM、同一对象内重复键、根元素后多余内容），且顶层为非空 JSON 对象；`package`（若提供）与 `import` 的 `preview`（若提供）须为 JSON 对象，除 `preview` 外顶层键值不为 `null`、`[]`、`{}`（`preview` 只要求是 JSON 对象，不单独规定或检查其内部结构与取值），否则报 `FORMAT_STRUCTURE_INVALID`；
   - 顶层含未知键（`import_preview` 只允许 `package`、`text`；`import` 只允许 `package`、`text`、`preview`；能力层测试另允许 `state`，HTTP 接口拒绝 `state`）报 `FORMAT_KEY_UNKNOWN`；
   - `import` 缺少 `preview` 报 `FORMAT_KEY_MISSING`；
   - `package` 与 `text` 必须恰好给出一个，否则报 `FORMAT_STRUCTURE_INVALID`；
   - 给出 `text` 但其值不是字符串，报 `FORMAT_VALUE_INVALID`。
2. **包原文格式检查（复用 `TypePackageReader`，`FORMAT_*`）**：
   - 按 `docs/tests/README.md` 第三节第 3 小节的四步顺序检查整个包，只报第一处 `FORMAT_*`；
   - `TypePackageReader` 通过后，若 `package` 为 `"内置"`（导入内置包），报 `FORMAT_UNSUPPORTED`。
3. **设计状态与跨设计草稿唯一性（`DESIGN_NAME_RESERVED`、`DESIGN_NOT_OPEN`、`DRAFT_ALREADY_EXISTS`）**：
   - 目标设计不存在且 `design.name` 以 `"级联："` 开头 → `DESIGN_NAME_RESERVED`；
   - 目标设计存在但状态为 `"已定稿"` 或 `"已放弃"` → `DESIGN_NOT_OPEN`；
   - 按 `pkg.types` 顺序检查：任一类型在其他进行中设计里已有草稿 → `DRAFT_ALREADY_EXISTS`。
4. **外键引用与库表约束检查，并在事务内套用（`REFERENCE_UNRESOLVED` → `STORAGE_CONFLICT`）**：
   - 先对整份包的全部条目做外键引用预检（带版本静态类型必须在已定稿版本中存在、内置类型必须存在、`ref_target` 目标必须在本类型参数或字段中存在；不带版本的静态类型按草稿规则放行并补登 `type_def`），不满足报 `REFERENCE_UNRESOLVED`；
   - 在当前事务内按第四节套用设计与草稿变更，若违反 `type-library.sql` 的唯一键、`chk_type_field_quantity` 或任一 `VARCHAR(N)` 列的字符宽度上限，回滚并报 `STORAGE_CONFLICT`。
5. **套用后定稿级静态检查与预览/确认收尾**：
   - 从当前事务连接读出套用后的设计包，在 `withoutDrafts()` 目录上运行 `StaticChecker.checkDesignPackage`（检查全部 S 组规则、V3、V6）：
     - 若 `errors` 非空：**回滚事务**：
       - 在 `import_preview` 中返回 `ok`：`{"valid": false, "errors": [{"rule": …, "at": …}, …]}`（按 `(rule, at)` 升序排列）；
       - 在 `import`（确认）中按第六节回滚并报 `IMPORT_PREVIEW_STALE`；
     - 若 `errors` 为空：生成下方第 2 小节的通过态预览结果 `actual`：
       - 在 `import_preview` 中**无条件回滚事务**，返回 `{"ok": actual}`；
       - 在 `import` 中按第六节与请求传入的 `preview` 严格比对，一致则提交事务并返回 `{"ok": actual}`，不一致则回滚并报 `IMPORT_PREVIEW_STALE`。

### 2. 通过态预览结果结构与固定顺序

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

- **外层键顺序**：`valid`、`design`、`design_action`、`description`（包内未写 `design.description` 时不写该键）、`description_action`、`types`。
- **`design_action`**：`"新建"` 或 `"替换"`。
- **`description_action`**（以原设计说明与包内说明对比；`design_action` 为 `"新建"` 时原说明视为空）：
  - 原无 → 包无，或原有 → 包有且逐字相同：`"不变"`；
  - 原无 → 包有：`"新增"`；
  - 原有 → 包有且不同：`"更新"`；
  - 原有 → 包无：`"清除"`。
- **`types` 数组顺序**：
  1. **保留的已有草稿**（按原设计内 `package_seq` 升序）：`action` 为 `"不变"` 或 `"修改"`；
  2. **新加入目标设计的类型**（按包内 `types` 顺序）：库中无已定稿版本的全新类型 `action` 为 `"新增"`；库中已有定稿版本的类型 `action` 为 `"基于已定稿"`，并附 `"base_version": 最新定稿版本号`；
     *（第 1 段 + 第 2 段的顺序，即导入落库后该设计内全部草稿的最终顺序。）*
  3. **删除的已有草稿**（按原设计内 `package_seq` 升序）：`action` 为 `"删除"`。

---

## 六、先预览后确认与过期拦截（`IMPORT_PREVIEW_STALE`）

1. **请求中的 `preview`**：`library.import` 要求顶层必带 `"preview"` 且其值为 JSON 对象（缺键报 `FORMAT_KEY_MISSING`，非 JSON 对象报 `FORMAT_STRUCTURE_INVALID`），不对其内部键值另定格式检查规则。
2. **提交条件**：前 4 步检查（格式、设计状态、V1、外键引用、库表约束）优先执行；进入第 5 步在写事务内按与预览同一路径重算得到 `actual` 后：
   - **当且仅当** `actual` 为通过态（`actual.valid === true`）**且** `actual` 与请求传入的 `preview` 按 JSON 严格相等时，提交事务并返回 `{"ok": actual}`；
   - **其余一切情况**（包括期间设计或草稿被改动、外部类型新出版本使 `base_version` 变化、确认重算变成 `actual.valid === false`、或客户端直接传入 `valid: false` / 不匹配的 `preview` 对象）一律**回滚事务**，报 `IMPORT_PREVIEW_STALE`（用户重新执行预览即可看到最新变更摘要或静态检查问题清单）。

---

## 七、能力、错误码与 HTTP 状态码映射

| 错误码 | 类别 | HTTP 状态码 | 触发能力 |
|---|---|---:|---|
| `FORMAT_STRUCTURE_INVALID` | 格式与写法不对 | `400` | `import_preview`、`import` |
| `FORMAT_KEY_MISSING` | 格式与写法不对 | `400` | `import_preview`、`import` |
| `FORMAT_KEY_UNKNOWN` | 格式与写法不对 | `400` | `import_preview`、`import` |
| `FORMAT_VALUE_INVALID` | 格式与写法不对 | `400` | `import_preview`、`import` |
| `FORMAT_UNSUPPORTED` | 格式与写法不对（含导入内置包） | `400` | `import_preview`、`import` |
| `DESIGN_NAME_RESERVED` | 格式与写法不对 | `400` | `import_preview`、`import` |
| `DESIGN_NOT_FOUND` | 找不到 | `404` | `export` |
| `DESIGN_NOT_OPEN` | 与现状冲突 | `409` | `export`、`import_preview`、`import` |
| `DESIGN_EMPTY` | 与现状冲突 | `409` | `export` |
| `DRAFT_ALREADY_EXISTS` | 与现状冲突 | `409` | `import_preview`、`import` |
| `REFERENCE_UNRESOLVED` | 与现状冲突 | `409` | `import_preview`、`import` |
| `STORAGE_CONFLICT` | 与现状冲突 | `409` | `import_preview`、`import` |
| `IMPORT_PREVIEW_STALE` | 与现状冲突（预览结果过期或不匹配） | `409` | `import` |

- `import_preview` 返回 `{"valid": false, "errors": [...]}` 时属于正常业务检查结果（非异常错误码），HTTP 状态码为 `200`。
