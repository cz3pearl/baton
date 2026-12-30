# 库表设计

> 日期：2026-12-10
> 依据：《元逻辑》（版本见 AGENTS.md 第 5 节）；交换格式 `docs/design/exchange-format.md`
> 对应计划：第 0.4 步；第 0.5.5 步改为多原因表 `type_version_cause` 并增加设计名称唯一约束
>
> 结构：一、范围与分工 → 二、类型库 → 三、运行 → 四、留给后续步骤定的事 → 五、验证

---

## 一、范围与分工

| 部分 | 本步做到什么程度 | 落地 |
|---|---|---|
| 类型库（定义） | 可以直接执行的 DDL：`docs/design/db/type-library.sql`；用脚本验证全部内置类型和两个样例设计包都能无损存入、原样还原 | 计划 2.1 把它原样作为新的 Flyway 迁移（`V5__type_library_schema.sql`） |
| 运行 | 表的划分、表之间的关系、必须现在就固定的原则（第三节）。每张表的列，由建它的那一步写迁移，在该阶段的测试用例设计（x.0）里一并评审 | 计划 3.1 起，用到哪张建哪张 |

迁移演进规则：建表迁移 `server/src/main/resources/db/migration/V5__type_library_schema.sql` 与 `docs/design/db/type-library.sql` 逐字节相同；将来表结构要改时，另加新的 Flyway 迁移并同步更新 `docs/design/db/type-library.sql` 与本文档，不修改已提交的 `V5__type_library_schema.sql`。

不动的：旧的 `concept_*` 表留到 9.1 下线；已有的 `ai_call_log` 沿用，在 4.5 增加列。

命名：类型库的表以 `type_` 开头，运行的表以 `run_` 开头。表结构的写法沿用现有迁移：`BIGINT` 自增主键、每列写注释、约束命名为 `uk_`、`fk_`、`chk_` 开头。

---

## 二、类型库

### 1. 表一览

| 表 | 一行是什么 |
|---|---|
| `type_design` | 一个设计 |
| `type_def` | 一个类型，按全名（不带版本） |
| `type_version` | 类型的一个已定稿版本、一份草稿，或一个内置类型 |
| `type_version_cause` | 版本升级的一个原因版本（V7） |
| `type_param` | 一个依据参数 |
| `type_field` | 一个字段 |
| `type_field_arg` | 字段上的一个传参 |
| `type_check` | 一条类型校验 |
| `type_field_check` | 一条字段校验 |
| `type_literal_ref` | 校验或传参原文中出现的一个类型字面量 |

```
type_design ─┐
             ▼
type_def ◄── type_version ◄─┬── type_version_cause ──► type_version（原因版本）
                            ├── type_param
                            ├── type_field ◄─┬── type_field_arg
                            │                └── type_field_check
                            └── type_check
type_literal_ref ──► type_check / type_field_check / type_field_arg（三选一）

类型引用（参数、字段、类型字面量）──► type_version（内置或已定稿）或 type_def（不带版本的静态类型）
引用目标 ──► type_field（排在前面的列表字段）或 type_param（列表参数）
```

### 2. 关键设计

| # | 设计 | 内容 | 理由 |
|---|---|---|---|
| 1 | 内置与静态同一套表 | `type_def.kind` 区分内置、静态。内置类型在 `type_version` 中只有一行，状态为 `BUILTIN`，没有版本号；7 个基础值类型的类别为 `VALUE`，只有名称和描述 | 决策 B；字段的类型无论内置还是静态，都用同一种外键引用 |
| 2 | 三种版本行 | `BUILTIN` 内置、`DRAFT` 草稿、`FINAL` 已定稿。只有已定稿有版本号。草稿和内置的 `unversioned_marker` 为 1，与类型组成唯一键，所以**一个类型同一时间最多一份草稿**由数据库保证（V1） | 用一个普通的唯一键实现，MySQL 和 H2 写法相同 |
| 3 | 类型引用四列 | `type_ref_kind` 加三列：`VERSION` 指向版本行（内置，或已定稿的“名字@版本”）；`DRAFT` 指向类型（同一设计内不带版本的草稿）；`DYNAMIC` 记 `{}` 里的路径原文。参数不能是动态类型 | 计划七中的草案；对象之间都是外键，动态类型的路径由 S16 检查 |
| 4 | 引用目标用外键 | `ref_field_id` 或 `ref_param_id`，二选一 | 引用目标是同一版本里的字段或参数，外键比存名字更可靠；还原时按种类写成 `members` 或 `$projects` |
| 5 | 校验分两张表 | 类型校验与字段校验分开存，各自的序号唯一 | 放在一张表里，“所属字段”为空的行之间序号无法用唯一键约束。序号就是定义位置中“类型校验n”“字段校验n”的 n |
| 6 | 类型字面量单独记 | 保存时按句法树从校验表达式和传参的值中提取类型字面量，各记一行外键（V2；文本字面量引号内与自然语言校验不算）。完整的依赖 = 字段类型 + 参数类型 + 类型字面量，不另建依赖表 | 原文中的类型名也要有外键保护；依赖表只是这三处之和，再存一份就是同一事实存两份 |
| 7 | 原文照存 | 定义句、表达式、自然语言校验、传参的值存原文；字段校验的简写已在录入时展开 | 计划策略第 5 条：这几样由解析器处理，存原文最直接 |
| 8 | 导出顺序 | `package_seq` 记类型在设计或内置包中的顺序，导出按它排列 | 导入再导出可以逐字节比较（交换格式第八节） |
| 9 | 不设级联动作 | 外键都不带 `ON DELETE` 动作；放弃设计、删除草稿时，程序按“类型字面量 → 传参、校验、升级原因 → 字段 → 参数 → 版本行”的顺序连同升级原因和版本行逐表删除；修改保存草稿时，更新版本行并保留其 `upgrade_reason` 与 `type_version_cause`，只按“类型字面量 → 传参、校验 → 字段 → 参数”的顺序重写下属表。其中字段须按版本整批删除，因为草稿里的引用目标可以指向后面的字段或自己 | 被引用的版本（含作为升级原因被引用的版本）删不掉，这正是 V9 要的；级联草稿修改保存后不丢失预记的升级原因；也避开 MySQL“外键动作列不能出现在 CHECK 中”的限制 |
| 10 | 取值码 | 数量 `REQUIRED`、`OPTIONAL`、`LIST`；作用对象 `SELF`、`EACH`、`WHOLE`；写法 `NATURAL`、`EXPRESSION`、`BUILTIN` | 与现有表的取值风格一致；与交换格式的中文取值一一对应 |

### 3. 哪些规则由数据库保证，哪些由程序保证

| 由数据库保证（违反时写入失败） | 由程序保证（有测试覆盖） |
|---|---|
| 自定义类型不在 `def/core/` 下（S17）；设计名称不重复（二、5） | 字段标识符和参数标识符互不重名（S20 跨两张表的部分）；人工新建的设计名称不以“级联：”开头（二、5） |
| 列表字段必须写至少几项，最多几项不小于至少几项、并且至少为 1（S6） | 引用目标是排在前面的列表字段或列表参数（S9） |
| 同一类型内字段的标识符、名称、序号不重复；参数的标识符、名称、序号不重复（S20 的一部分） | 不带版本的引用在定稿时必须是同一设计内的草稿，带版本的引用必须是本设计无草稿的类型的最新定稿版本（二、5、V3） |
| 一个参数只传一次（S7 的一部分） | 已定稿的版本不能修改、不能删除（V1、V9） |
| 一个类型同一时间最多一份草稿（V1）；版本号不重复 | 只有内置类型可以用内置校验（S18）；字段校验的作用对象与字段数量相符（列表写每项或整体，非列表写本身） |
| 取值方式与类型引用的组合合法；参数不能是动态类型 | 类型字面量表与原文句法树一致 |
| 版本行的状态、版本号、设计、升级原因取值（V7）、不再推荐的组合合法；同一版本的原因顺序与原因版本不重复，原因不指向自身 | 升级原因为级联时至少记一个原因版本，为自身修改（以及普通草稿、内置类型）时没有原因版本（V7） |
| 所有对象之间的引用都存在（外键） | 外键目标的状态与同版本归属（`VERSION` 引用指向 `BUILTIN`/`FINAL` 行、`cause_version_id` 指向 `FINAL` 行、`ref_field_id`/`ref_param_id` 属于同一 `version_id`）；其余静态规则（S 组）、V3、V6 |

### 4. 与交换格式的对应

| 交换格式 | 表.列 |
|---|---|
| 设计包 `design.name`、`design.description` | `type_design.name`、`description` |
| 类型 `identifier` | `type_def.full_name` |
| 类型 `name`、`description`、`sentence` | `type_version.name`、`description`、`sentence` |
| 类型在包中的顺序 | `type_version.package_seq` |
| `language_version` | `type_version.language_version`（同一个包内一致） |
| 参数 `identifier`、`name`、`quantity`、`type` | `type_param.identifier`、`name`、`quantity`、类型引用四列中的前三列 |
| 字段 `identifier`、`name`、`quantity`、`description` | `type_field` 同名列 |
| 字段 `list_spec.min_items`、`max_items` | `type_field.min_items`、`max_items` |
| 字段 `type` | `type_field.value_mode = TYPE` 加类型引用四列 |
| 字段 `ref_target` | `type_field.value_mode = REF` 加 `ref_field_id` 或 `ref_param_id` |
| 传参 `param`、`value` | `type_field_arg.param_identifier`、`value_text` |
| 字段校验 `scope`、`form`、`content` | `type_field_check` 同名列 |
| 类型校验 `form`、`content`（作用对象恒为“本身”） | `type_check.form`、`content` |
| 内置包 `value_types` | `type_version.category = VALUE` 的内置行 |

### 5. 定稿时表里发生什么

以设计为单位定稿（二、5；V2、V3），在一个事务里完成：

1. 设计内每份草稿：状态改为 `FINAL`，填上下一个版本号，`unversioned_marker` 清空，记定稿时间；普通草稿 `upgrade_reason` 填 `SELF`，级联设计中的级联草稿保留创建时记下的 `CASCADE` 与 `type_version_cause` 行，并沿用底稿的 `deprecated`；
2. 本设计内各草稿指向本设计草稿的类型引用（参数、字段、类型字面量）：从 `DRAFT` 改为 `VERSION`，指向刚定稿的版本；
3. 本设计内校验表达式句法树中不带版本的类型字面量，补上版本号（文本字面量引号内与自然语言校验中的文字不改）；
4. 设计状态改为 `FINALIZED`。

此后这些版本行和它们的下属行不再改动。第五节的验证脚本按这个过程模拟了一次。

---

## 三、运行

### 1. 原则

这些原则决定表的骨架，现在就固定下来，后续步骤建表时遵守：

| 编号 | 原则 | 落实 |
|---|---|---|
| R1 | **一个实例一行，标识全局唯一。** 根实例、复合字段下的实例、列表中的每一项，各占 `run_instance` 的一行；`ident` 列在全部执行、全部历史（包括作废的）范围内唯一。根实例的标识就是执行标识 | 一、3；G3：作废的行不删，唯一键保证标识不复用 |
| R2 | **处理完就不再改。** 实例处理完成后，它的行和字段值的行不再更新；重新生成时插入新实例，旧实例只写一次作废标记、原因和由哪次重新生成引起 | G4；五、15 |
| R3 | **位置不存字符串，靠外键推出。** 实例记上层实例和所在字段，实例位置沿上层链推出；实例的类型指向 `type_version` 或 `run_dynamic_type`；引用值指向被引用的实例；出处指向素材文档和起止 | 一、3；G2 可以用一条查询检查：没有作废的引用不会指向已作废的实例 |
| R4 | **素材文档不可改。** 原始数据有改动，作为新文档加入，并记下它替换了哪份文档 | 一、3；五、15 |
| R5 | **执行计划存快照。** 见第 3 小节 | 五、3；V9 |
| R6 | **动态定义的定义数据存成实例。** 它的类型指向内置的 `value_type_def` 或 `composite_type_def`，各字段存在字段值里；提升为静态类型时，再写进类型库的表 | 二、3；附录 A、B |
| R7 | **只增不删。** 问题记录、人工注解、AI 调用记录全部保留 | 五、11；六 |

### 2. 表的划分

| 表 | 存什么 | 主要内容 | 由哪一步建 |
|---|---|---|---|
| `run_execution` | 一次执行（一个环节） | 执行标识（即根实例标识）；环节标识；入口类型版本；状态；结局；绑定的上游执行；被哪次执行取代 | 3.1 |
| `run_plan` | 执行计划 | 与执行一对一；计划快照；快照格式的版本 | 3.3 |
| `run_material_doc` | 素材文档 `src/dN` | 所属执行；文档序号（执行内唯一）；来源（原始数据 / 用户补充）；正文；替换了哪份文档 | 4.1 |
| `run_instance` | 实例 | 标识；所属执行；上层实例；所在字段；列表中的顺序；类型（静态版本或动态类型，二选一）；处理状态；作废标记、原因、由哪次重新生成引起 | 4.2 |
| `run_instance_material` | 实例的素材 | 实例；顺序；素材文档；起止；来源（上层传下 / 回查并入 / 用户补充） | 4.2 |
| `run_field_value` | 字段值（提取结果） | 实例；字段标识符；列表中的顺序；值的种类（字面量 / 下层实例 / 引用 / 定义数据）；字面量的规范写法；下层实例；被引用的实例；出处种类；状态；受阻于哪个问题；暂缺的说明 | 4.2 |
| `run_value_source` | 出处的素材位置 | 字段值；素材文档；起止；推断的依据另记依据实例 | 4.2（出处定位在 4.6） |
| `run_problem` | 问题记录 | 种类；所属执行；位置（实例，或链接问题的定义位置原文）；发现于（定义位置原文或核验种类）；判断；起因（另一个问题）；交给谁；结局 | 4.4 |
| `run_problem_step` | 问题的处理经过 | 问题；顺序；处理动作；结果 | 4.4 |
| `ai_cache` | AI 调用缓存 | 指纹（唯一）；调用种类；提示词模板版本；模型实例；固定输入；输出。`ai_call_log` 增加调用种类、指纹、是否命中缓存、关联的执行 | 4.5 |
| `run_unassigned` | 未归属信息 | 实例；素材位置；被哪一层的字段覆盖而消去 | 5.8 |
| `run_annotation` | 人工注解 | 所属执行与单调注解序号（`a1, a2...`）；提问当时的复合实例与字段标识符；对应待引导问题；用户补充素材文档；提问原文；影响范围判定三态（`DEFAULT_LOCAL` / `NO_PROPAGATE` / `PROPAGATED`）、传递终点祖先实例与理由；重生成原起点与新建起点实例（只增不删，无 `updated_at`） | 6.2 建表（6.3 填充影响范围判定） |
| `run_annotation_evidence` | 人工注解上浮依据片段 | 所属注解与执行；片段顺序；用户补充素材文档；`1` 基双闭 Unicode 码点起止区间 `[start_pos, end_pos]` | 6.2 建表（6.3 填充 `PROPAGATED` 依据） |
| `run_dynamic_type` | 动态类型 | 定义它的实例和字段标识符（两者唯一，即身份）；定义数据实例；可读名；执行安排快照 | 7.1 |
| `run_chain`、`run_stage`、`run_stage_arg` | 执行链 | 链名；环节标识、顺序、入口类型版本；依据参数标识符及来源原文（如 `{plan.projects}`） | 8.1；届时 `run_execution` 增加所属环节 |

“发现于”和链接问题的“位置”存定义位置原文，不用外键：它们可能指向动态类型的校验，而动态类型的定义存在实例里，不在类型库的表中。规范也要求记录动态类型的校验位置时同时记下校验原文（一、3）。

### 3. 执行计划：存快照

计划九中“执行计划的存法”留到本步定。结论：**存快照**，一份执行计划一行，内容为 JSON。

- **V9 要保留的，就是执行时用的那份计划。** 快照就是它本身，不会因为以后改了推导逻辑而变样。
- **计划完全由定稿的定义推出。** 拆成表等于把类型库的内容再存一份。
- **只有执行器读它，而且是整份读。** 重新生成时，在内存里按计划中的依赖关系查找受影响的内容，不需要跨执行用 SQL 查询。
- **代价是不能用 SQL 直接查计划的内部。** 执行查看页（3.4）解析快照后显示。

快照的格式在 3.0 设计测试用例时定，带格式版本号。动态类型的执行安排（7.1）同样存快照。

### 4. 人工注解表与同执行复合外键（`V14`，步骤 `6.2`）

迁移 `V14__run_annotation_schema.sql` 遵循 `R1`–`R7`（位置由外键沿父链实时派生、零 JSON 大字段存结构化事实、`1` 基双闭 Unicode 码点区间、只增不删无 `updated_at`、全部外键零 `ON DELETE` / `ON UPDATE` 级联动作），一次性建齐步骤 `6.2` 与 `6.3` 所需结构：

1. **三张父表 `(id, execution_id)` 复合唯一约束补齐**：
   - 在 `run_material_doc`、`run_instance`、`run_problem` 上分别新增 `uk_run_material_doc_id_exec`、`uk_run_instance_id_exec`、`uk_run_problem_id_exec`（均为 `UNIQUE (id, execution_id)`），使 MySQL 8 InnoDB 与 H2 `MODE=MySQL` 双引擎均可直接建立跨表同执行复合外键，从物理层彻底阻断跨执行串单引用。
2. **`run_annotation`（14 列 + 主键 + 13 条命名约束）**：
   - 列：`id`、`execution_id`、`annotation_no`（执行内从 `1` 单调递增，导出标识 `a1, a2...`）、`asking_instance_id`、`asking_field_ident VARCHAR(128)`、`problem_id`、`material_doc_id`、`question_text TEXT`、`impact_status VARCHAR(24)`（`DEFAULT_LOCAL` / `NO_PROPAGATE` / `PROPAGATED`）、`target_instance_id`、`impact_reason TEXT`、`regen_start_instance_id`、`new_start_instance_id`、`created_at`；
   - 唯一约束：`uk_run_annotation_id_exec (id, execution_id)`（供子表同执行复合外键引用）、`uk_run_annotation_exec_no (execution_id, annotation_no)`、`uk_run_annotation_exec_doc (execution_id, material_doc_id)`（同一份用户补充文档最多绑定一条人工注解）；
   - 无级联外键：`fk_run_annotation_execution (execution_id)`，以及 6 条带 `, execution_id` 的同执行复合外键 `fk_run_annotation_asking_inst`、`fk_run_annotation_problem`、`fk_run_annotation_doc`、`fk_run_annotation_target_inst`、`fk_run_annotation_regen_start`、`fk_run_annotation_new_start`；
   - 检查约束：`chk_run_annotation_no`（`annotation_no >= 1`）、`chk_run_annotation_impact`（`DEFAULT_LOCAL` 要求终点与理由均空；`NO_PROPAGATE` 要求终点空且理由非空；`PROPAGATED` 要求终点与理由均非空且 `target_instance_id <> asking_instance_id`）、`chk_run_annotation_regen_pair`（`regen_start_instance_id` 与 `new_start_instance_id` 同时为空或同时非空且互不相等）。
3. **`run_annotation_evidence`（7 列 + 主键 + 5 条命名约束）**：
   - 列：`id`、`annotation_id`、`execution_id`、`seq`、`material_doc_id`、`start_pos`、`end_pos`；
   - 命名约束：`uk_run_annotation_ev_seq (annotation_id, seq)`、2 条无级联同执行复合外键 `fk_run_annotation_ev_ann (annotation_id, execution_id)` 与 `fk_run_annotation_ev_doc (material_doc_id, execution_id)`、`chk_run_annotation_ev_seq (seq >= 1)`、`chk_run_annotation_ev_range (start_pos >= 1 AND end_pos >= start_pos)`。
4. **库表物理约束与程序层核对分工及清理顺序**：
   - 数据库物理保证：同执行归属、注解序号与补充文档唯一、`impact_status` 三态列配对与禁自传递、重生成起点新旧成对不相等、依据片段序号与区间下界关系、无级联防误删父行；
   - 程序层保证：`material_doc_id` 的 `source_kind = 'USER_SUPPLEMENT'`、`asking_instance_id` 为业务 `COMPOSITE` 实例且 `asking_field_ident` 为其声明字段、`target_instance_id` 为沿 `parent_instance_id` 向上的严格业务复合祖先、`run_annotation_evidence` 仅在 `PROPAGATED` 时写入且 `material_doc_id` 等于父注解 `material_doc_id`、`end_pos <= char_count`；
   - 测试清表顺序：因外键全部无 `ON DELETE` 级联，清理运行表时须先 `DELETE FROM run_annotation_evidence`、再 `DELETE FROM run_annotation`，随后再按外键子表到父表清理 `run_unassigned`、`run_problem*`、`run_instance*`、`run_material_doc`、`run_plan`、`run_execution`、`run_ident`。

---

## 四、留给后续步骤定的事

| 事项 | 本步的处理 | 在哪一步定 |
|---|---|---|
| 内置类型的种子数据怎么写 | 已由 `BuiltinSeedSqlGenerator` 从 `docs/design/types/builtin.json` 机械生成为 `V6__type_library_builtin_seed.sql`（紧随 `V5__type_library_schema.sql` 之后，不写死主键 `id`，外键按唯一键子查询取得）；读出后与 `builtin.json` 逐字节一致 | 2.1（已落地） |
| 运行各表的列 | 第三节给出骨架和主要内容 | 各阶段的 x.0 与建表步骤 |
| 列表字段的“字段级状态”与逐项结果是否分表 | `run_field_value` 每个列表项一行；列表整体的状态（如项数不足的“缺失”）放在哪里，届时决定 | 4.0 |
| 验证台的运行记录 `verify_run` | 计划第六节列为可选；阶段 1 不连数据库 | 用到时 |

---

## 五、验证

脚本 `docs/design/db/tools/roundtrip.py` 把 `type-library.sql` 机械地转成 SQLite 建库，打开外键和 CHECK 约束，然后做三件事：

| 验证 | 结果 |
|---|---|
| 往返：存入内置包和两个设计包，再从表中还原成 JSON，与原文件逐字节比较 | `builtin.json`、`samples.json`、`goal.json` 三份都逐字节一致。共写入 32 个类型、13 个参数、110 个字段、14 个传参、24 条类型校验、46 条字段校验、1 个类型字面量 |
| 定稿：把构件样例设计的 12 份草稿定稿为版本 1，设计内的引用全部锁定为 `@1`，再还原核对 | 一致；定稿后能为同一类型新开草稿，级联版本能记录多个原因版本 |
| 约束反例：逐条写入违反约束的数据 | 44 条全部被拒绝，并且每一条都是被预期的那条约束拦下 |

SQLite 能验证表结构、外键、唯一键和 CHECK 约束的逻辑。MySQL 和 H2 特有的写法（`AUTO_INCREMENT`、注释、`ON UPDATE CURRENT_TIMESTAMP`），在 2.1 建迁移时由真实数据库验证。

运行方法（在仓库根目录）：

```
python3 docs/design/db/tools/roundtrip.py docs/design/db/type-library.sql docs/design/types
```

最后一行应输出“全部通过”。

种子迁移读出核对（在 SQLite 中依次执行建表迁移 `V5` 与种子迁移 `V6`，按外键还原内置包并与 `builtin.json` 逐字节比较）：

```
python3 docs/design/db/tools/roundtrip.py --verify-seed \
  server/src/main/resources/db/migration/V5__type_library_schema.sql \
  server/src/main/resources/db/migration/V6__type_library_builtin_seed.sql \
  docs/design/types/builtin.json
```

应输出各表种子行数、`种子迁移还原 builtin.json：逐字节一致`，最后一行输出“全部通过”。
