# 阶段 6（异常修补与人工交互）里程碑验证与复盘记录

- **基线提交**：`33c77a27f0c52e25c5f668b16f272f540ed7aabfb6ac2ce3bb49850ad5fc7ad5`（`step 6.4(4/4): 同步执行接口与页面设计文档、编写6.4交付说明并完成全套无过滤验证`）
- **关联需求单**：`REQ-20261231-004`（阶段 6 里程碑验证与复盘、后台里程碑详情可视底账及后续阶段续排）
- **验证日期**：`2027-01-02`
- **规范与计划依据**：`AGENTS.md` 第 5 节指定的规范文件（当前为 `v9.20`，一、3、五、4–5、五、9、五、11–16、六、七 `V9`、`G1`–`G4`）与实施计划文件（当前为 `v14`，第三节阶段 6 里程碑、第四节 `6.0`–`6.4`、第六节第 1/4 小节、第八节第 7–8 条）、`docs/design/execution-plan-api.md`、`docs/design/execution-plan-pages.md`、`docs/design/build-progress.md`、`docs/process/review-checklist.md` 第九章、`docs/process/decisions.md`（`DEC-20261229-01`、`DEC-20261229-02`、`DEC-20261230-01`、`DEC-20261231-01`）

---

## 1. 环境与隔离

### 1.1 离线归档构建、独立临时库实例与正式库零触碰护栏

1. **离线归档构建（不触碰主仓库构建产物）**：
   - 将基线提交 `33c77a2` 源码通过 `git archive` 解出至 `/tmp/baton-m6-check/src-33c77a2`，独立打包产出 `/tmp/baton-m6-check/src-33c77a2/server/target/baton-0.0.1-SNAPSHOT.jar`（`30947683` 字节）：
     `SHA-256 = 0f62b873ddccc7a6270af3bd6af6241085ac17029da20c1744843ccba8534702`
   - 主仓库工作区与 `server/target/` 在整个里程碑隔离验证与清理阶段（第 1–3 节）前后经 `stat` 摘要对照（保存在 `/tmp/baton-m6-check/state/repo_target_before.json`）确认逐字未变。

2. **三个独立临时库与两个非 `8080` 临时实例**：
   - **真实 MySQL 专项回归库**：`baton_check_m6_mysql`，从归档目录运行全量 `@Tag("mysql")` 集成、物理约束与并发隔离测试（`78/78` 通过），完成后立即在 `finally` 中执行 `DROP DATABASE baton_check_m6_mysql`。
   - **核对实例（A2）**：端口 `18086`（`PID 77977`），绑定独立临时库 `baton_check_m6_auto`（Flyway 自动执行 `V1`–`V14` 共 `14` 条迁移至 `V14__run_annotation_schema.sql`，共 `34` 张表，`success = 1`）；完成构建进度全接口、验证台 `2892` 例全量回归、12 组覆盖 `6.1`–`6.4` 全机制的假 AI 双算比对及 18 个样例类型前置边界核对后，立即终止进程并执行 `DROP DATABASE baton_check_m6_auto`。
   - **演示实例（B）**：端口 `8081`（`PID 80557`），绑定独立临时库 `baton_check_m6_demo`（Flyway 自动执行 `V1`–`V14` 至 `V14__run_annotation_schema.sql`，共 `34` 张表）及专用演示静态资源目录 `/tmp/baton-m6-check/web-demo`；完成本机 AGY 真模型三笔端到端执行（`r01` 重复引文 `QUOTE_AMBIGUOUS` `502` 护栏留痕、`r03` 引导问答 + `NO_PROPAGATE` 注解 + 重新生成直达“已结束 / 完成”、`r05` `6.1` 推断未果 → `记为暂缺` → `B16` 零模型人工确认直达“已结束 / 完成”）及浏览器纯视觉走查后，立即关闭浏览器、终止进程并执行 `DROP DATABASE baton_check_m6_demo`。

3. **正式库 `baton` 全程 34 张表四次只读对账与零变化证明**：
   - 里程碑验证全程正式服务 `8080`（`PID 61888`）保持只读未触碰；在准备前基线（`prod_db_before.json`）、A2 完成后（`prod_db_after_a2.json`）、B 真模型与视觉走查完成后（`prod_db_after_walkthrough.json`）、临时实例与临时库清理后（`prod_db_after_cleanup.json`）四次采集正式库 `baton` 全部 `34` 张表的 `COUNT(*)` 与 `CHECKSUM TABLE`，四次快照逐表逐字完全一致（`0` 差异），`flyway_schema_history` 最后一条始终为 `V14__run_annotation_schema.sql`（`installed_rank = 13, version = 14, checksum = -2043542636, success = 1`）：

| 表名 | 准备前基线（行数 / `CHECKSUM`） | A2 完成后 | 视觉走查后 | 临时库清理后 |
|---|---|---|---|---|
| `ai_cache` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `ai_call_log` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `ai_model_instance` | `12` / `2891657002` | `12` / `2891657002` | `12` / `2891657002` | `12` / `2891657002` |
| `ai_provider_config` | `7` / `16339209` | `7` / `16339209` | `7` / `16339209` | `7` / `16339209` |
| `concept_definition` | `2` / `1598403940` | `2` / `1598403940` | `2` / `1598403940` | `2` / `1598403940` |
| `concept_element` | `9` / `45522115` | `9` / `45522115` | `9` / `45522115` | `9` / `45522115` |
| `concept_version` | `2` / `197617708` | `2` / `197617708` | `2` / `197617708` | `2` / `197617708` |
| `flyway_schema_history` | `13` / `1317845298` | `13` / `1317845298` | `13` / `1317845298` | `13` / `1317845298` |
| `requirement` | `167` / `564704170` | `167` / `564704170` | `167` / `564704170` | `167` / `564704170` |
| `run_annotation` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_annotation_evidence` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_execution` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_field_state` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_field_value` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_ident` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_instance` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_instance_material` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_material_doc` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_plan` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_problem` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_problem_material` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_problem_step` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_unassigned` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_value_source` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `type_check` | `10` / `872427967` | `10` / `872427967` | `10` / `872427967` | `10` / `872427967` |
| `type_def` | `14` / `4286824907` | `14` / `4286824907` | `14` / `4286824907` | `14` / `4286824907` |
| `type_design` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `type_field` | `34` / `4176025244` | `34` / `4176025244` | `34` / `4176025244` | `34` / `4176025244` |
| `type_field_arg` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `type_field_check` | `15` / `2436360859` | `15` / `2436360859` | `15` / `2436360859` | `15` / `2436360859` |
| `type_literal_ref` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `type_param` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `type_version` | `14` / `3265852338` | `14` / `3265852338` | `14` / `3265852338` | `14` / `3265852338` |
| `type_version_cause` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |

   - 清理完成后当次 `lsof -nP -iTCP -sTCP:LISTEN | grep -i java` 确认全机仅 `8080`（`PID 61888`）一个 Java 监听进程；`SHOW DATABASES LIKE 'baton_check_%'` 输出为空。

### 1.2 演示页面唯一差异证明（`web-demo.diff`）

`/tmp/baton-m6-check/web-demo` 相对 `33c77a2` 归档源码 `web/` 的递归 `diff -ruN`（保存在 `/tmp/baton-m6-check/state/web-demo.diff`）证明仅修改了顶栏副标题一行：

```diff
diff -ruN /tmp/baton-m6-check/src-33c77a2/web/index.html /tmp/baton-m6-check/web-demo/index.html
--- /tmp/baton-m6-check/src-33c77a2/web/index.html	2026-12-31 14:32:20
+++ /tmp/baton-m6-check/web-demo/index.html	2027-01-02 15:13:56
@@ -12,7 +12,7 @@
     <div class="topbar-left">
       <div>
         <h1>Baton 控制台</h1>
-        <p class="subtitle">需求固化追踪、概念定义拆解与 AI 模型调用管理（数据源：MySQL <code>baton</code> 库）</p>
+        <p class="subtitle">演示实例：临时库 baton_check_m6_demo（端口 8081）</p>
       </div>
       <nav class="tab-nav">
         <button type="button" class="tab-btn active" data-tab="requirements">需求管理</button>
```

---

## 2. A 部分：机械核对

### 2.1 A1 计划对账（阶段 6 `6.0`–`6.4` 共 5 步）

阶段 6（异常修补与人工交互，共 5 步）均由自动推进框架在运行目录 `20261221-085539` 中完成全套验证（`VERIFY_SUITE`）与独立核验（`VERIFY_IMPL`）后快进合入 `main`：

| 步骤 | 计划验收要求 | 合入提交（关联需求单 / 决定） | 对应产物 / 能力 / 用例组 / 迁移 | 实测数字与出处（取自各步 `05b-suite-r*.json`、`08-merge-stage3.json` 及当前 `main`） |
|---|---|---|---|---|
| `6.0` 阶段 6 测试用例设计与评审 | 覆盖矩阵没有空格 | `055ed17`、`c7a1bc6`、`b375cad`、`72b96cb`、`7cbbcfe`（`REQ-20261229-006`，`DEC-20261229-01`、`DEC-20261229-02`） | `TC-RUN-{LOOKUP,GUIDE,IMPACT,END}.json`（`4` 组 `260` 例）、`reference_{ai,unit,run}.py`、`casecheck.py`、`docs/tests/README.md` §三.10、`docs/delivery/6.0.json` | 新增 `4` 个用例组共 `260` 例，全仓增至 `36` 组 `2892` 例、覆盖矩阵 `1923` 格（`0` 空格）；合入时双口径核对 `casecheck = 2892`、验证台已注册 `2632/2632`（`0` 轮代码修正） |
| `6.1` 缺失的异常修补：回查（三项回查核验、上报派发不足）、推断（推断核验）与来源不成立 | 对应用例通过 | `e203e71`、`1567453`、`090ad6a`、`dcbc523`、`7fcc59a`（`REQ-20261230-003`） | `VerifyLookbackAttributionCallContract`、`InferCallContract`、`VerifyInferenceCallContract`、`unit.lookup`、`RunRuntimeService`、`TC-RUN-LOOKUP.json`（`58` 例）、`docs/delivery/6.1.json` | 合入时 `./bin/check.sh` 两段 Surefire `3197` + `26`、`@Tag("mysql")` `68` 项、验证台已注册 `2690/2690`（`2632 + 58`）通过（`1` 轮代码修正消除独立事务并发写 `ai_cache` 间隙锁死锁） |
| `6.2` 引导与回答：生成引导问题、按位置先序、回答登记素材与人工注解、局部重生成与记暂缺 | 对应用例通过；页面上完成一问一答 | `788f780`、`ad54f6c`、`80ca261`、`838aea0`（`REQ-20261230-005`） | `V14__run_annotation_schema.sql`、`GenerateGuideQuestionCallContract`、`unit.guide_question`、`run.answer_local`、`run.mark_missing_temp`、`/api/executions/{guide-question,answer,mark-missing-temp}`、`web/executions.js`（`B14`、`B15`）、`TC-RUN-GUIDE.json`（`93` 例）、`docs/delivery/6.2.json` | 合入时 `./bin/check.sh` 两段 Surefire `3304` + `27`、`@Tag("mysql")` `73` 项、Flyway 升至 `v14`（`34` 张表）、验证台已注册 `2783/2783`（`2690 + 93`）通过（`0` 轮代码修正） |
| `6.3` 影响范围判定：默认不传递、需传递时确定本环节终点并向下重生成（含多段 `quotes` 派发） | 对应用例通过 | `c3f6377`、`189fe7f`、`7a301ef`、`19da210`（`REQ-20261231-001`，`DEC-20261231-01`） | `DetermineImpactScopeCallContract`、多段 `quotes` 派发、`unit.impact_scope`、`run.answer_with_impact`、`POST /api/executions/answer` 原位升级、`TC-RUN-IMPACT.json`（`77` 例）、`docs/delivery/6.3.json` | 合入时 `./bin/check.sh` 两段 Surefire `3396` + `27`、`@Tag("mysql")` `76` 项、验证台已注册 `2860/2860`（`2783 + 77`）通过（`0` 轮代码修正） |
| `6.4` 结束判定：完成、受阻自动未完成与暂缺的人工确认 | 对应用例通过 | `7b69110`、`310b2a0`、`c2f0cfa`、`33c77a2`（`REQ-20261231-003`） | 三分支终态收口、`run.confirm_missing_temp`、`POST /api/executions/confirm-missing-temp`、`pending_missing_confirmation` 单源切片、`web/executions.js`（`B16`）、`ConsoleSmokeTest`（增至 `28` 项）、`TC-RUN-END.json`（`32` 例）、`docs/delivery/6.4.json` | 合入与当前 `main` 上：`./bin/check.sh` 两段 Surefire `3431` + `28`（`0` 失败、`0` 跳过）、`@Tag("mysql")` `78` 项、`casecheck` 与验证台根节点收敛至全量 `2892/2892`（`36` 组）全部通过（`0` 轮代码修正） |

### 2.2 A2 构建进度全接口核对、验证台 2892 例回归、18 个样例类型边界与 12 组阶段 6 场景双算（`18086` / `baton_check_m6_auto`）

在归档源码目录 `/tmp/baton-m6-check/src-33c77a2` 与隔离实例 `18086`（`baton_check_m6_auto`）运行 `/tmp/baton-m6-check/run_a2.py`（完整结构化报告保存在 `/tmp/baton-m6-check/auto/a2_report.json`）：

1. **真实 MySQL `@Tag("mysql")` 全量回归（`baton_check_m6_mysql`）**：Surefire 实测 `78` 项全部通过（`failures = 0, errors = 0, skipped = 0`），完整覆盖 `V1`–`V14`（含 `run_annotation` 与 `run_annotation_evidence` 复合外键、三态 `impact_verdict` `CHECK` 约束、无模型下暂缺确认并发互斥及 `ai_cache` 并发写入零死锁）。
2. **构建进度全接口与交付说明归属核对**：
   - `GET /api/progress` 返回 `plan_file = "docs/implementation-plan-v14.md"`，`completed_steps = 61` / `total_steps = 74`，`next_step.step = "7.0"`（阶段 `0`、`1`、`2`、`3`、`P`、`4`、`5`、`6` 状态均为 `"已完成"`，阶段 6 完成步数为 `5/5`）；
   - 对全部 `61` 个已完成/已并入步骤逐一调用 `GET /api/progress/steps/{stepId}` 全部返回 `HTTP 200`（`99.99` 精确返回 `HTTP 404`）；
   - `GET /api/progress/capabilities` 返回全部 `78` 个已注册能力（第 1–8 层分别为 `6 + 5 + 3 + 14 + 7 + 23 + 11 + 9 = 78`，其中阶段 6 在第 7 层新增 `unit.lookup`、`unit.guide_question`、`unit.impact_scope` 共 `3` 个运行单元能力，在第 8 层新增 `run.answer_local`、`run.mark_missing_temp`、`run.answer_with_impact`、`run.confirm_missing_temp` 共 `4` 个实例与环节能力），每项均关联有效步骤功能归属。
3. **验证台根节点 `2892/2892` 与阶段 6 四组按用例组运行回归及库表守恒**：
   - `POST /api/workbench/run {"nodeId":"root"}` 返回 `totalCases = 2892, passedCases = 2892, failedCases = 0`（第 1–8 层依次为 `323/323`、`238/238`、`548/548`、`301/301`、`158/158`、`613/613`、`465/465`、`246/246`）；
   - 对阶段 6 四个用例组分别调用 `POST /api/workbench/run {"nodeId":"group:<GROUP>"}` 全部通过（`TC-RUN-LOOKUP = 58`、`TC-RUN-GUIDE = 93`、`TC-RUN-IMPACT = 77`、`TC-RUN-END = 32`，合计 `260` 例）；
   - 回归前后 `baton_check_m6_auto` 全部 `34` 张表 `COUNT(*) + CHECKSUM TABLE` 零变化。
4. **语言样例集 18 个已定稿类型前置边界实测**：
   - 导入定稿 `samples.json`（`12` 个类型）与 `goal.json`（`6` 个类型）并生成保存 `18` 份 `baton-plan/1` 计划：`6` 个无动态类型静态入口类型全部就绪可运行；`8` 个含动态类型槽位类型在 `POST /api/executions/start` 前置精确返回 `409 DYNAMIC_TYPE_NOT_SUPPORTED` 且 `34` 张表零变化；`4` 个带未绑定入口参数子类型精确返回 `409 ENTRY_PARAMS_UNBOUND` 且 `34` 张表零变化。
5. **覆盖 `6.1`–`6.4` 全部核心机制的 12 组假 AI 双算比对（`0` 差异）**：
   经 `18086` 的 `POST /api/workbench/try`（运行目标能力并对存活根实例交叉运行 `unit.render`）与 Python 参考实现 `reference_run.py` / `reference_unit.py` / `reference_render.py` 逐键序双算，12 组全部 `100%` 一致：

| 场景编号 | 能力与核心验证命题 | 执行状态 / 结局 | 实例（活跃/作废）/ 问题 / 注解 / AI 调用（缓存） | 双算结果（含 `unit.render` 单源一致性） |
|---|---|---|---|---|
| `M6-TC-RUN-LOOKUP-031` | `run.execute`（`6.1` `team@1`）：子实例向根回查落库 `"原文（回查）"` 并上报 `"派发不足"` 交设计，负责人经引用选择推断补齐 | `已结束` / `完成` | `3 / 0` / `3` / `0` / `34 (0)` | `0` 差异；上报设计问题不阻塞完结 |
| `M6-TC-RUN-LOOKUP-033` | `run.execute`（`6.1` `portfolio@1` 六层树）：核验②排除兄弟占用后跨两层回查成功，负责人跨 3 跳回查未果后推断选定沈括 | `已结束` / `完成` | `7 / 0` / `4` / `0` / `61 (0)` | `0` 差异；六层树回查与推断混合闭合 |
| `M6-TC-RUN-GUIDE-009` | `unit.guide_question`（`6.2` `team@1`）：S4 字段交错先序选取首子实例 `members[1]#is_member` 提问 | — | `0 / 0` / `0` / `0` / `1 (0)` | `0` 差异；`asking_field = "is_member"` |
| `M6-TC-RUN-GUIDE-012` | `unit.guide_question`（`6.2` `schedule@1`）：多字段矛盾沿 `cause_problem_id` 携带 `asked_questions` 轮询推进至 `end_at` | — | `0 / 0` / `0` / `1` / `11 (0)` | `0` 差异；`asking_field = "end_at"` |
| `M6-TC-RUN-GUIDE-018` | `run.answer_local`（`6.2` `team@1`）：复合列表子实例补充回答仅局部重建 `members[2]`，兄弟 `members[1]` 零作废零重跑 | `已结束` / `完成` | `3 / 1` / `1` / `1` / `45 (2)` | `0` 差异；父实例原位换绑完结 |
| `M6-TC-RUN-GUIDE-028` | `run.mark_missing_temp`（`6.2` `portfolio@1`）：`team#members` 记暂缺后同层引用与跨层传参 `project#milestones` 不动点级联暂缺 | `执行中` / — | `3 / 0` / `1` / `0` / `3 (0)` | `0` 差异；渲染四个 `（待补：…）` 占位并待人工确认 |
| `M6-TC-RUN-IMPACT-025` | `run.answer_with_impact`（`6.3` `team@1`）：`NO_PROPAGATE` 落表注解并仅局部重建提问子实例，父与兄弟零作废 | `已结束` / `完成` | `3 / 1` / `1` / `1` / `46 (2)` | `0` 差异 |
| `M6-TC-RUN-IMPACT-027` | `run.answer_with_impact`（`6.3` `portfolio@1` 四层树）：`PROPAGATED` 上浮至中间层 `project` 重建，根 `portfolio` 原位换绑零作废 | `已结束` / `完成` | `6 / 5` / `2` / `1` / `94 (21)` | `0` 差异；`21` 次调用命中缓存 |
| `M6-TC-RUN-IMPACT-028` | `run.answer_with_impact`（`6.3` `team@1`）：`PROPAGATED` 上浮父 `team` 混排单段 `quote` 与跨文档多段 `quotes`，未波及兄弟 100% 命中缓存 | `已结束` / `完成` | `3 / 3` / `1` / `1` / `63 (10)` | `0` 差异；严格防止全子树广播串味 |
| `M6-TC-RUN-END-006` | `run.mark_missing_temp`（`6.4` `team@1`）：最后一条待引导记为暂缺后因并存受阻字段，不等人工确认直接收口为未完成 | `已结束` / `未完成` | `2 / 0` / `3` / `0` / `25 (3)` | `0` 差异 |
| `M6-TC-RUN-END-010` | `run.confirm_missing_temp`（`6.4` `portfolio@1` 四层树）：零 AI 模型下核对暂缺与暂缓校验双集合，自底向上封板完成 | `已结束` / `完成` | `6 / 0` / `1` / `0` / `54 (4)` | `0` 差异；暂缺元数据完整保留 |
| `M6-TC-RUN-END-013` | `run.confirm_missing_temp`（`6.4` `schedule@1`）：零 AI 模型下提交 `"放弃"`，实例保持处理中并流转为未完成 | `已结束` / `未完成` | `1 / 0` / `1` / `0` / `10 (1)` | `0` 差异 |

---

## 3. B 部分：演示实例本机 AGY 真模型运行与浏览器纯视觉走查（`http://127.0.0.1:8081`）

严格遵守 `docs/process/review-checklist.md` 第九章全部四条规矩（仅连接绑定 `baton_check_m6_demo` 的 `8081` 演示实例；固定视口 `1440×900`；全程只使用白名单视觉工具 `browser_navigate`、`browser_take_screenshot`、`browser_mouse_click_xy`、`browser_mouse_wheel`、`browser_type`、原生 `<select>` 四步例外规程 `browser_snapshot` + `browser_select_option` 以及 `browser_close`，零脚本求值、零控制台/网络面板读取、零按无障碍引用点击普通按钮；每次写操作前均先凭当次截图核对顶栏演示副标题与屏幕预期；走查截图保存在 `/tmp/baton-m2-playwright/m6-*.png`）：

1. **构建进度总览与步骤 `6.4` 步内回归（`m6-01`～`m6-05c`）**：
   - 打开 `http://127.0.0.1:8081/#progress`，截图确认顶栏副标题显示 `演示实例：临时库 baton_check_m6_demo（端口 8081）`；总览右上角显示 `已完成 61 / 74 步`，下一步指向 `7.0`（`阶段 7：动态类型`），`阶段 6：异常修补与人工交互`（`5 / 5`）显示绿色 `已完成`。
   - 展开阶段 6 步骤表点击进入 `6.4 · 结束判定` 详情页，点击 `运行这一步的全部用例`，页面弹出绿条 `已完成本步全部用例运行（共 1 个用例组，32 个用例：32 个通过，0 个失败）。`（`m6-05c`）。

2. **真模型运行 1（`r01` 与 `r03`，`def/goal/resource@1` `资源`）：跨文档重复引文 `502 QUOTE_AMBIGUOUS` 护栏留痕、跨执行去标识 `ai_cache` 命中、页面一问一答、影响范围判定注解与四字节表情 `🚀` 码点零偏移高亮直达“完成”（`m6-06b`～`m6-26f`）**：
   - **引文唯一性护栏实测（`r01`）**：在 `#executions` 预览并保存 `def/goal/resource@1` 执行计划 `r01`（环节 `res_guide_s1`），按原生 `<select>` 四步规程选定 `agy-gemini-4-hydrogen-high`，录入首字符为 `🚀` 的 `47` 码点素材：`🚀算力资源台账：GPU推理算力池，当前状态为还要获取（台账未记载任何获取来源，尚待人工确认）。`。启动执行后，引擎检出 `#类型校验1`（`{status} 等于 "已有" 或 {source} 不为空`）不成立记 `p1`（`矛盾`），自动局部重抽 `1` 次仍无来源后派生 `p2`（`矛盾`，`交给用户`）停在 `"执行中"` 并展开 `B14 人工引导问答与记暂缺` 面板（`m6-11`）。点击 `生成引导问题` 产出自然语言问题与 `已有` / `还要获取` 候选项；首次故意输入复述 `src/d1` 实体词的回答（`🚀用户补充确认：GPU推理算力池当前状态仍为还要获取，获取来源为2027年度专项研发预算采购。`），重生成抽取 `content` 时模型输出短引文 `"GPU推理算力池"` 同时命中 `src/d1` 与 `src/d2` 两处，服务端严格触发 `502 AI_OUTPUT_INVALID (QUOTE_AMBIGUOUS)` 保护、保留前序已登记的 `src/d2` 与末尾 `FAILED` 调用日志且不污染 `ai_cache`，页面在 `#exec-action-error` 清晰呈现错误原因与断点续跑面板（`m6-15`）。
   - **跨执行缓存复用与一问一答直达“已结束 / 完成”（`r03`）**：点击 `以此入口重新预览` 新建 `r03`（环节 `res_guide_s2`，验证 `G3` 作废标识不复用），以同一 `47` 码点原始素材启动执行——前序去标识指纹直接命中 `ai_cache`（耗时由 `83.7s` 降至 `23.9s`，`#1`、`#2`、`#3`、`#6` 均为 `0 ms 命中缓存`），停在 `p2` 待引导；点击 `生成引导问题`（`13.0s`）显示 `当前该项既未确认为"已有"，也未填写获取来源，存在矛盾，请确认其状态是"已有"还是"还要获取"？`，在回答框输入 `28` 码点补充说明 `🚀人工补充说明：获取渠道为2027年度专项研发预算采购。` 并点击 `提交回答并重新生成`（`m6-24b`）：
     - 服务端在同一写事务连接上登记 `src/d2`（`用户补充`），调用 `影响范围判定`（`9.7s`）判定 `NO_PROPAGATE` 写入人工注解 `a1`，作废旧实例 `r03` 重建 `r04`（`content = "GPU推理算力池"` 出处 `原文 src/d1/9~16`、`status = "还要获取"` 出处 `原文 src/d1/18~26`、`source = "2027年度专项研发预算采购"` 出处 **`用户补充 src/d2/9~27`**），通过 `#类型校验1` 与终态 `还原检查`（`13.5s`），将 `p2` 结案为 **`已解决（用户补充）`**，页面弹出绿条 **`已提交补充回答（登记 src/d2、人工注解 a1）并完成运行（状态：已结束，结局：完成）。`**，单源渲染句输出 **`GPU推理算力池（还要获取，来源：2027年度专项研发预算采购）`**（`m6-25`、`m6-26a`）；
     - `B15 人工注解记录` 准确展示 `a1`、`判定不向上传递 (NO_PROPAGATE)`、判定理由与 `旧起点实例 r03 -> 新建实例 r04` 追溯（累计 `12` 次调用，`4` 次命中缓存，`12` 成功 `0` 失败）；点击 `#source` 的出处芯片 `src/d2/9~27`，`B9` 在首字符 `🚀` 之后零偏移以黄色 `<mark>` 精确包裹第 `9~27` 码点 **`获取渠道为2027年度专项研发预算采购`**（句末第 `28` 码点 `。` 未被误包，`m6-26f`），完整兑现计划第三节阶段 6 里程碑“在页面上回答问题，执行走到‘完成’”。

3. **真模型运行 2（`r05`，`def/goal/restriction@1` `限制`）：`6.1` 单值必填缺失推断 → `6.2` 记为暂缺 → `6.4` `B16` 零模型人工确认完成（`m6-28`～`m6-34b`）**：
   - 返回列表预览并保存 `def/goal/restriction@1` 执行计划 `r05`（环节 `restr_temp_s3`），选定 `agy-gemini-4-hydrogen-high`，录入 `65` 码点素材：`🚀项目纪要片段：上线交付前必须通过全部自动化冒烟测试（纪要仅记录该要求内容，未说明该项性质属于刚性还是弹性，无任何依据可作判断）。`。
   - 点击 `启动执行`（`57.9s`）：引擎抽出 `content = "上线交付前必须通过全部自动化冒烟测试"` 并通过自然语言字段校验；在单值必填选择字段 `nature`（`性质`）本层未找到后，自动触发步骤 `6.1` 的 **`推断`** 调用，模型如实返回 `found: false` 后将问题 `p1`（`缺失`）转交用户停在 `"待引导"`（`m6-31`）。
   - 在 `B14` 下方“暂时给不出时记为暂缺”表单填入 `由谁提供：质量与发布委员会`、`何时提供：2027-01-15终审前` 并点击 `记为暂缺`（`m6-32b`）：系统零 AI 调用即时弹出绿条 `已将问题 p1 记为暂缺（由 质量与发布委员会 于 2027-01-15终审前 提供；剩余待引导 0 项）。`，自动切换展开 **`B16 待确认暂缺字段与暂缓校验`** 面板（`暂缺字段 1 项`、`暂缓校验 0 项`，完整展示 `inst/restr_temp_s3[r05]/nature` 与提供人/时机及 `确认完成` / `放弃（记为未完成）` 双按钮，`m6-33`）。
   - 在 `B16` 点击 **`确认完成`**：系统在零 AI 模型调用下即时将 `r05` 封板为 `已完成` 并完整保留 `#nature` 的 `暂缺` 状态与提供人/时机说明，顶栏与提示条同步更新为 **`已确认暂缺字段与暂缓校验，执行 r05 已封板完结（状态：已结束，结局：完成）。`**，单源渲染句输出 **`上线交付前必须通过全部自动化冒烟测试（（待补：性质））`**（`m6-34`、`m6-34b`）。

---

## 4. C 部分：阶段 6 复盘材料与结论

### 4.1 规范核查

1. **阶段 6 全链路未发现新的规范漏洞（无需修改规范文件）**
   - **材料**：步骤 `6.0` 启动前上报的“暂缺”字段还原检查三态排除、下游不动点依赖级联、三分支结束确认、复合多段出处 `quotes` 精准派发（防全子树广播串味）以及单值必填字段回查/推断边界已升版写入规范 `v9.20`（`DEC-20261229-01`、`DEC-20261229-02`）。经 `6.0`–`6.4` 全仓 `2892/2892` 用例、A2 覆盖 `6.1`–`6.4` 的 12 组双算比对、真实 MySQL `78/78` 物理约束与并发测试以及 B 部分真模型引导问答与暂缺人工确认走查验证，规范 `v9.20` 在异常修补、人工交互、影响范围判定与结束判定上完全自洽闭合。
   - **结论**：规范保持 `v9.20` 不变，无需修改规范文件，可直接进入阶段 7（动态类型）。

### 4.2 运行期间审查观察与韧性改进复盘

1. **运行目录 `observations.md` 阶段 6 新增非阻塞观察为 `0` 条**：
   - `6.0`、`6.2`、`6.3`、`6.4` 共 `4/5` 步均在 `round 0`（`0` 轮代码修正）一次通过全套验证与独立核验；`6.1` 在 `round 1` 修复 `ai_cache` 并发写入间隙锁死锁（`7fcc59a`）后一次通过；阶段 5 复盘记录的 `reference_unit.py` 多层祖先兄弟校验跨层传播冗余已在 `6.0` 同步清理闭环。
2. **价值观驱动自主裁决与网络多级重试显著提升无人值守连续性**：
   - `DEC-20261229-02` 收紧非硬阻断 `ESCALATE_USER` 后，`6.1`–`6.4` 全程零产品取舍停机；`DEC-20261230-01`（远端 Git `25s × 5` 重试）与 `DEC-20261231-01`（`agy -p` 瞬时网络 `30s..180s` 五级退避重试 + `--accept-rebuilt-branch` `patch-id` 机械核验）落地后，`6.3` 剩余子目标与 `6.4` 全流程一气呵成直达 `milestone-6`。

### 4.3 真模型与视觉走查工程观察（1 项非阻塞提示词可优化点，不涉及规范改动）

1. **实例同时挂载 `原始数据` 与 `用户补充` 多份文档且存在重复短词时，抽取/选择提示词可提醒模型携带相邻上下文保证 `quote` 唯一**
   - **材料**：在真模型运行 `r01` 中，当用户补充回答重复抄写了 `src/d1` 已有的实体名 `"GPU推理算力池"` 时，重建实例可见素材同时包含 `src/d1` 与 `src/d2`；极速模型 `gemini-4-hydrogen-high` 在抽取 `content` 时仅截取最短词 `"GPU推理算力池"` 作为 `quote`，被 `SrcQuoteLocator` 按规范机械唯一性规则准确拦截为 `502 AI_OUTPUT_INVALID (QUOTE_AMBIGUOUS)`（零脏数据、零坏缓存，而在 `r03` 用户仅补充增量事实信息时一次通过完结）。
   - **出处**：`server/src/main/resources/baton/prompts/extract/v1.txt`、`select/v1.txt`，截图 `m6-15-r01-answer-502.png`。
   - **结论**：服务端机械唯一性门卫与 `502` 断点留痕行为完全正确（严守可信出处铁律，绝不猜测落点）；后续提示词打磨时可在 `extract` / `select` 模板补充一句提示：“当输入包含多份素材文档且目标短词在多处出现时，`quote` 应包含该词所在文档的相邻前后文字，使其在给定素材范围内唯一匹配”。

### 4.4 后台里程碑详情可视底账增强与阶段 7–9（`7.0` → `9.2`）推进衔接

1. **后台「构建进度」里程碑目标、状态与详情档案直览（响应 `REQ-20261231-004` 与人本根公理 `A-01`–`A-04`）**：
   - 在独立特性分支扩展构建进度模块读取计划第三节「阶段总览」的阶段范围与里程碑验证目标，新增 `GET /api/progress/milestones/{stageKey}` 只读接口与 `#progress` 页内 `B7` 里程碑详情视图（支持 `#progress/milestone-<stageKey>` 直达与阶段前后切换），让用户在后台直接看清全部已完成阶段（`0`–`6`、`P`）的核心成就与里程碑核验复盘档案，以及后续待推进阶段（`7`–`9`）的里程碑目标与步骤验收清单。
2. **阶段 7（动态类型，`7.0`–`7.5` → `milestone-7`）及后续阶段队列配置**：
   - 在 `docs/process/pipeline-queue.json` 中将 `milestone-6` 标为 `RESOLVED`，续排阶段 7（`7.0` 配置 `allow_paths: ["docs/tests/**", "server/src/test/resources/lang/TC-RUN*.json", "server/src/test/resources/lang/TC-DYN*.json", "server/src/test/resources/lang/TC-RENDER*.json"]`，随后依次推进 `7.1 → 7.2 → 7.3 → 7.4 → 7.5 → milestone-7` 门禁）及阶段 8–9 路线队列（含 `9.2` 前置的 `gate-step-9-2-agents` 受保护文件门禁），保持每个阶段末 `MILESTONE_GATE` 为 `OPEN` 确保主事者在里程碑节点掌握关键底账与收放主导权。
