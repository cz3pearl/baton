# 阶段 4（运行底座，含前置阶段 P 构建进度）里程碑验证与复盘记录

- **基线提交**：`1ae2e228157f6f7c214d053f06bcefee624317722330e95674b06f086febe2c7`（`docs(delivery): 编写步骤 4.6 交付说明并完成全套验证闭环 (step 4.6)`）
- **关联需求单**：`REQ-20261224-004`（阶段 4 里程碑验证与复盘，一并验收不设独立门禁的阶段 P 构建进度视图）
- **验证日期**：`2026-12-24`
- **规范与计划依据**：`AGENTS.md` 第 5 节指定的规范文件（当前为 `docs/meta-logic-v9.18.md`，一、1–5、二、4 E1–E3、五、2、五、6–7、五、11–12 G1–G4、五、15–16、六）与实施计划文件（当前为 `docs/implementation-plan-v14.md`，第三节阶段 P 与阶段 4 里程碑、第四节 `P.1a`–`P.3` 与 `4.0`–`4.6`、第六节第 4 小节、第八节第 7–8 条）、`docs/design/build-progress.md`、`docs/design/db-schema.md`、`docs/process/review-checklist.md` 第九章、`docs/process/decisions.md`（`DEC-20261218-02`、`DEC-20261220-01`、`DEC-20261220-02`、`DEC-20261221-01`、`DEC-20261221-02`、`DEC-20261221-03`）

---

## 1. 环境与隔离

### 1.1 离线归档构建、独立临时库实例与正式库零触碰护栏

1. **离线归档构建（不触碰主仓库构建产物）**：
   - 将基线提交 `1ae2e22` 源码通过 `git archive` 解出至 `/tmp/baton-m4-check/src-1ae2e22`，独立打包产出 `/tmp/baton-m4-check/src-1ae2e22/server/target/baton-0.0.1-SNAPSHOT.jar`（`30020527` 字节）：
     `SHA-256 = a2e62bc99080325af21e2619da2a83237379a071aeed107e2293f1b340c6dbcd`
   - 主仓库工作区与 `server/target/` 在整个里程碑隔离验证与清理阶段（第 1–3 节）前后经 `stat` 对照（保存在 `/tmp/baton-m4-check/state/repo_target_before.json`）确认完全未变。

2. **三个独立临时库与两个非 `8080` 临时实例**：
   - **真实 MySQL 专项回归库**：`baton_check_m4_mysql`，从归档目录运行全量 `@Tag("mysql")` 集成与物理约束核对测试（`34/34` 通过），完成后立即执行 `DROP DATABASE baton_check_m4_mysql`。
   - **核对实例（A2）**：端口 `18084`（`PID 56541`），绑定独立临时库 `baton_check_m4_auto`（Flyway 自动执行 `V1`–`V12` 共 `12` 条迁移至 `V12__ai_call_framework_schema.sql`，共 `31` 张表，`success = 1`）；完成 A2 全量验证与 42 步假 AI 链路双算比对后立即终止进程并执行 `DROP DATABASE baton_check_m4_auto`。
   - **演示实例（B）**：端口 `8081`（`PID 56818`），绑定独立临时库 `baton_check_m4_demo`（Flyway 自动执行 `V1`–`V12` 共 `12` 条迁移至 `v12`，共 `31` 张表）及专用演示静态资源目录 `/tmp/baton-m4-check/web-demo`；完成 B 浏览器视觉走查后立即关闭浏览器、终止进程并执行 `DROP DATABASE baton_check_m4_demo`。

3. **正式库 `baton` 全程 31 张表四次只读对账与零变化证明**：
   - 里程碑验证全程正式服务 `8080`（`PID 48546`）保持只读未触碰；在准备前基线（`prod_db_before.json`）、A2 完成后（`prod_db_after_a2.json`）、B 视觉走查完成后（`prod_db_after_walkthrough.json`）、临时实例与临时库清理后（`prod_db_after_cleanup.json`）四次采集正式库 `baton` 全部 `31` 张表的 `COUNT(*)` 与 `CHECKSUM TABLE`，四次快照逐表逐字完全一致（`0` 差异），`flyway_schema_history` 最后一条始终为 `V12__ai_call_framework_schema.sql`（`installed_rank = 11, version = 12, checksum = -2078277067, success = 1`）：

| 表名 | 准备前基线（行数 / `CHECKSUM`） | A2 完成后 | 视觉走查后 | 临时库清理后 |
|---|---|---|---|---|
| `ai_cache` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `ai_call_log` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `ai_model_instance` | `12` / `2891657002` | `12` / `2891657002` | `12` / `2891657002` | `12` / `2891657002` |
| `ai_provider_config` | `7` / `16339209` | `7` / `16339209` | `7` / `16339209` | `7` / `16339209` |
| `concept_definition` | `2` / `1598403940` | `2` / `1598403940` | `2` / `1598403940` | `2` / `1598403940` |
| `concept_element` | `9` / `45522115` | `9` / `45522115` | `9` / `45522115` | `9` / `45522115` |
| `concept_version` | `2` / `197617708` | `2` / `197617708` | `2` / `197617708` | `2` / `197617708` |
| `flyway_schema_history` | `11` / `3862140633` | `11` / `3862140633` | `11` / `3862140633` | `11` / `3862140633` |
| `requirement` | `139` / `1863560834` | `139` / `1863560834` | `139` / `1863560834` | `139` / `1863560834` |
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

   - 清理完成后当次 `lsof -nP -iTCP -sTCP:LISTEN | grep -i java` 确认全机仅 `8080`（`PID 48546`）一个 Java 监听进程；`SHOW DATABASES LIKE 'baton_check_%'` 输出为空。

### 1.2 演示页面唯一差异证明（`web-demo.diff`）

`/tmp/baton-m4-check/web-demo` 相对 `1ae2e22` 归档源码 `web/` 的递归 `diff -ruN`（保存在 `/tmp/baton-m4-check/state/web-demo.diff`）证明仅修改了顶栏副标题一行：

```diff
diff -ruN /tmp/baton-m4-check/src-1ae2e22/web/index.html /tmp/baton-m4-check/web-demo/index.html
--- /tmp/baton-m4-check/src-1ae2e22/web/index.html	2026-12-24 05:51:46
+++ /tmp/baton-m4-check/web-demo/index.html	2026-12-24 07:03:21
@@ -12,7 +12,7 @@
     <div class="topbar-left">
       <div>
         <h1>Baton 控制台</h1>
-        <p class="subtitle">需求固化追踪、概念定义拆解与 AI 模型调用管理（数据源：MySQL <code>baton</code> 库）</p>
+        <p class="subtitle">演示实例：临时库 baton_check_m4_demo（端口 8081）</p>
       </div>
       <nav class="tab-nav">
         <button type="button" class="tab-btn active" data-tab="requirements">需求管理</button>
```

---

## 2. A 部分：机械核对

### 2.1 A1 计划对账（阶段 P `P.1a`–`P.3` 与阶段 4 `4.0`–`4.6`）

阶段 P（构建进度，共 4 步）与阶段 4（运行底座，共 7 步）均由自动推进框架在运行目录 `20261221-085539` 中完成全套验证（`VERIFY_SUITE`）与独立核验（`VERIFY_IMPL`）后快进合入 `main`：

| 步骤 | 计划验收要求 | 合入提交（关联需求单 / 决定） | 对应产物 / 测试类 / 用例组 / 迁移 | 实测数字与出处（取自各步 `05b-suite-r*.json`、`08-merge-stage3.json` 及当前 `main`） |
|---|---|---|---|---|
| `P.1a` 交付说明核对程序 | `mvn test` 通过，其中 `T5` 全部通过；`casecheck` 全量核对通过 | `90c36cf`、`dbf82cc`、`2fcf87b`、`a4832c1`（`REQ-20261221-002`，`DEC-20261218-02`、`DEC-20261220-02`、`DEC-20261221-01`～`03`） | `PlanReader`、`DeliveryNoteReader`、`DeliveryChecker`、`PlanAndExtractorUnitTest`、`DeliveryCounterexampleTest`（`T5`）、`docs/delivery/P.1a.json` | 合入时 `./bin/check.sh` 两段 Surefire `1917` + `21`（新增 `92` 项单测与 `T5` 单点反例测试）、`@Tag("mysql")` `21` 项、`casecheck` 与验证台 `1568/1568` 全过（`1` 轮代码修正） |
| `P.1b` 补写交付说明（`0.1`–`3.4`）与真实仓库 `T1`–`T4` | `mvn test` 通过，其中 `T1`–`T5` 全部通过；每个已注册能力、每个用例组都有归属 | `705a30c`、`93ad347`、`8ac63d4`（`REQ-20261221-005`） | `docs/delivery/0.1.json`～`3.4.json`（`35` 份）+ `P.1b.json`、`RealRepositoryDeliveryTest`（`T1`–`T4`） | 合入时 `./bin/check.sh` 两段 Surefire `1919` + `21`、`@Tag("mysql")` `21` 项、`casecheck` 与验证台 `1568/1568` 全过（`0` 轮代码修正） |
| `P.2` 构建进度只读接口 | 接口测试覆盖正常、步骤不存在、核对不通过三种情况；核对不通过时整体报错；`./bin/check.sh` 通过 | `eb61af6`、`7cb21d2`、`0579a56`（`REQ-20261221-006`） | `ProgressService`、`ProgressController`、`WorkbenchService`（`group:<GROUP>` 节点运行）、`ProgressControllerTests`、`docs/design/build-progress.md` §4、`docs/delivery/P.2.json` | 合入时 `./bin/check.sh` 两段 Surefire `1927` + `21`、`@Tag("mysql")` `21` 项、`casecheck` 与验证台 `1568/1568` 全过（`0` 轮代码修正） |
| `P.3` 构建进度页签与验证台反向标注 | `./bin/check.sh` 通过；冒烟测试覆盖 `G1`–`G4` 与错误态 | `ecf28e2`、`c753dd9`、`d0f8175`、`b7c7cc9`（`REQ-20261221-007`） | `web/progress.js`、`web/workbench.js`、`ConsoleSmokeTest`（增至 `25` 项）、`docs/design/build-progress.md` §5、`docs/delivery/P.3.json` | 合入时 `./bin/check.sh` 两段 Surefire `1927` + `25`、`@Tag("mysql")` `21` 项、`casecheck` 与验证台 `1568/1568` 全过（`0` 轮代码修正） |
| `4.0` 阶段 4 测试用例设计与评审（含假 AI 脚本格式） | 覆盖矩阵没有空格 | `a7ebece`、`90105bb`、`5dc1262`、`5ec2bce`、`f4d6ce5`（`REQ-20261222-001`，`DEC-20261220-01`） | `TC-SRC.json`（`82` 例）、`TC-INST.json`（`164` 例）、`TC-EVAL.json`（`94` 例）、`TC-PROB.json`（`123` 例）、`TC-AI.json`（`80` 例）、`TC-SRC-LOC.json`（`39` 例）、`reference_{src,inst,eval,prob,ai}.py`、`casecheck.py`、`docs/tests/README.md` §三.8、`docs/delivery/4.0.json` | 新增 `6` 个用例组共 `582` 例，全仓增至 `24` 组 `2150` 例、覆盖矩阵 `1730` 格（`0` 空格）；合入时双口径核对 `casecheck = 2150`、验证台已注册 `1568/1568` 通过（`1` 轮用例修正） |
| `4.1` 素材：文档 `src/dN` 登记、字符位置与不可变 | `TC-SRC` 全部通过 | `ebf5d92`、`c198332`、`d4ebda1`、`391d609`（`REQ-20261223-002`） | `V9__run_material_doc_schema.sql`、`SrcRuntimeService`、`SrcCapabilities`（`5` 个能力）、`TC-SRC.json`、`RunMaterialDocMigrationTest`、`SrcRuntimeTest`、`MySqlSrcExecutionTest`、`docs/delivery/4.1.json` | 合入时 `./bin/check.sh` 两段 Surefire `2017` + `25`、`@Tag("mysql")` `24` 项、Flyway 升至 `v9`、验证台已注册 `1650/1650`（`1568 + 82`）通过（`1` 轮测试注释与精确条数断言修正） |
| `4.2` 实例与值：全局唯一标识、出处状态、`G4` 与 `G3` | `TC-INST` 全部通过，包括尝试修改已完成实例被拒绝 | `46e0c32`、`583075f`、`b2bea72`、`57e387f`（`REQ-20261223-003`） | `V10__run_instance_schema.sql`（`5` 张表）、`InstRuntimeService`、`InstCapabilities`（`7` 个能力）、`TC-INST.json`、`RunInstanceMigrationTest`、`InstRuntimeTest`、`MySqlInstExecutionTest`、`docs/delivery/4.2.json` | 合入时 `./bin/check.sh` 两段 Surefire `2191` + `25`、`@Tag("mysql")` `27` 项、Flyway 升至 `v10`、验证台已注册 `1814/1814`（`1650 + 164`）通过（`0` 轮代码修正） |
| `4.3` 表达式求值：四值逻辑、时间比较与值类型定义 | `TC-EVAL` 全部通过 | `7145eb3`、`d23f865`、`91c2b36`（`REQ-20261223-004`） | `ExpressionEvaluator`、`RelativeTimeOrderComparator`、`EvalCapabilities`（`eval.expression`）、`TC-EVAL.json`、`ExpressionEvaluatorTest`、`docs/delivery/4.3.json` | 合入时 `./bin/check.sh` 两段 Surefire `2290` + `25`、`@Tag("mysql")` `27` 项、验证台已注册 `1908/1908`（`1814 + 94`）通过（`0` 轮代码修正） |
| `4.4` 问题记录：问题表配置、记录格式与字段状态联动 | `TC-PROB` 全部通过 | `eee2484`、`2fd0fb3`、`02a5200`、`f78e9ce`（`REQ-20261224-001`） | `V11__run_problem_schema.sql`（`3` 张表 + `blocked_by_problem_id` 外键）、`ProbRuntimeService`、`ProbCapabilities`（`6` 个能力）、`TC-PROB.json`、`RunProblemMigrationTest`、`ProbRuntimeTest`、`MySqlProbExecutionTest`、`docs/delivery/4.4.json` | 合入时 `./bin/check.sh` 两段 Surefire `2423` + `25`、`@Tag("mysql")` `30` 项、Flyway 升至 `v11`、验证台已注册 `2031/2031`（`1908 + 123`）通过（`0` 轮代码修正） |
| `4.5` AI 调用框架：固定 JSON 约定、格式校验、留痕、缓存、重试与假 AI | `TC-AI` 全部通过：同一输入第二次命中缓存；格式不合格的输出被拒绝 | `8b25781`、`644f122`、`9481465`、`1895d27`（`REQ-20261224-002`） | `V12__ai_call_framework_schema.sql`（`ai_cache` + `ai_call_log` 框架列扩展）、`AiRuntimeService`、`FakeAiScriptEngine`、`ExtractCallContract`、`AiCapabilities`（`3` 个能力）、`TC-AI.json`、`AiCallFrameworkMigrationTest`、`AiRuntimeTest`、`MySqlAiExecutionTest`、`docs/delivery/4.5.json` | 合入时 `./bin/check.sh` 两段 Surefire `2515` + `25`、`@Tag("mysql")` `33` 项、Flyway 升至 `v12`、验证台已注册 `2111/2111`（`2031 + 80`）通过（`0` 轮代码修正） |
| `4.6` 出处定位：原文引文机械查找与素材位置生成 | `TC-SRC` 中定位的用例（`TC-SRC-LOC`）通过 | `3e2fed1`、`53a0335`、`1ae2e22`（`REQ-20261224-003`） | `SrcRuntimeService`、`QuoteLocationResult`、`SrcCapabilities`（`src.locate_quote`）、`TC-SRC-LOC.json`、`SrcRuntimeTest`、`MySqlSrcExecutionTest`、`docs/delivery/4.6.json` | 合入与当前 `main` 上：`./bin/check.sh` 两段 Surefire `2559` + `25`（`0` 失败、`0` 跳过）、`@Tag("mysql")` `34` 项、`casecheck` 与验证台根节点收敛至 `2150/2150`（`24` 组）全部通过（`0` 轮代码修正） |

### 2.2 A2 构建进度全接口核对、验证台 2150 例回归与假 AI 运行底座 42 步端到端双算（`18084` / `baton_check_m4_auto`）

在归档源码目录 `/tmp/baton-m4-check/src-1ae2e22` 与隔离实例 `18084`（`baton_check_m4_auto`）运行 `/tmp/baton-m4-check/run_a2_and_start_demo.py`（完整结构化报告保存在 `/tmp/baton-m4-check/auto/a2_report.json`）：

1. **真实 MySQL `@Tag("mysql")` 全量回归（`baton_check_m4_mysql`）**：Surefire 实测 `34` 项全部通过（`failures = 0, errors = 0, skipped = 0`），覆盖 `V1`–`V12` 全部物理约束、列宽分类、并发事务隔离及 `src.*` / `inst.*` / `prob.*` / `ai.*` MySQL 双端核对。
2. **阶段 P 构建进度全接口与交付说明归属核对**：
   - `GET /api/progress` 返回 `plan_file = "docs/implementation-plan-v14.md"`，`completed_steps = 46` / `total_steps = 74`，`next_step.step = "5.0"`（阶段 `0`、`1`、`2`、`3`、`P`、`4` 状态均为 `"已完成"`，完成步数分别为 `9/9`、`9/9`、`12/12`、`5/5`、`4/4`、`7/7`）；
   - 对全部 `46` 个已完成/已并入步骤逐一调用 `GET /api/progress/steps/{stepId}` 全部返回 `HTTP 200`（不存在的步骤 `99.99` 精确返回 `HTTP 404`）；
   - `GET /api/progress/capabilities` 返回全部 `58` 个已注册能力（第 1–6 层分别为 `6 + 5 + 3 + 14 + 7 + 23 = 58`，其中第 6 层“运行原子”精确为阶段 4 新增的 `23` 个能力），每项均至少关联 1 条已核对的步骤功能归属。
3. **验证台根节点 `2150/2150` 与按用例组运行回归及库表守恒**：
   - `POST /api/workbench/run {"nodeId":"root"}` 返回 `totalCases = 2150, passedCases = 2150, failedCases = 0`（第 1 层词法 `323/323`、第 2 层句法 `238/238`、第 3 层定义与检查 `548/548`、第 4 层类型库 `301/301`、第 5 层链接 `158/158`、第 6 层运行原子 `582/582`）；
   - 对阶段 4 六个用例组分别调用 `POST /api/workbench/run {"nodeId":"group:<GROUP>"}` 全部通过（`TC-SRC = 82`、`TC-INST = 164`、`TC-EVAL = 94`、`TC-PROB = 123`、`TC-AI = 80`、`TC-SRC-LOC = 39`）；
   - 回归前后 `baton_check_m4_auto` 全部 `31` 张表 `COUNT(*) + CHECKSUM TABLE` 完全不变。
4. **真实 MySQL 样例集定稿与执行准备**：经 `/api/type-library/designs/import/preview` → `/import` → `/finalize` 定稿 `samples.json`（`12` 个类型）与 `goal.json`（`6` 个类型），并在 `def/sample/basic/person@1`（`人`）上经 `POST /api/executions/preview` → `POST /api/executions/prepare` 准备落库 `r01`、`r02` 两笔执行与 `baton-plan/1` 计划快照。
5. **假 AI 运行底座 `42` 步端到端串联与 Python 参考实现双算比对（`0` 差异）**：
   以语言样例集类型 `def/sample/basic/person@1` 为入口，将前一步导出状态连续投影送入下一步，经 `18084` 的 `POST /api/workbench/try` 与 `reference_{link,src,inst,eval,prob,ai}.py` 同步执行 `42` 步操作，逐递归节点核对返回值与 JSON 对象键序全部 `100%` 一致：

| 链路分段 | 串联能力与关键验证命题 | Java 服务与参考实现双算实测结果 |
|---|---|---|
| ① 执行准备（`S01`–`S02`） | `link.prepare_execution` 创建同入口 `def/sample/basic/person@1` 的两笔执行 `r01`、`r02`（环节 `person_s1`） | 分配标识 `r01`、`r02`，生成 `baton-plan/1` 快照，键值与键序 `0` 差异 |
| ② 素材登记、Unicode 码点切片与不可变（`S03`–`S05`） | `src.register_doc` 为 `r01` 登记含四字节表情 `🚀` 与重复/唯一片段的原始数据 `src/d1`；`src.read_doc` 读取 `src/d1/6~9`；`src.update_doc` 尝试篡改 `src/d1` | `src/d1` 按码点准确计数；`src/d1/6~9` 精确返回 `"林晓峰🚀"`（`slice_length = 4`）；篡改被 `MATERIAL_DOC_IMMUTABLE` 拒绝且状态零变化 |
| ③ 根实例创建（`S06`） | `inst.create_root` 为 `r01` 创建根实例并绑定初始素材 `["src/d1"]` | 复用执行标识 `r01`（位置 `inst/person_s1[r01]`），按 `S4` 顺序初始化全部 7 个字段为 `"待处理"` |
| ④ 假 AI 脚本校验、不合格输出拒绝、同输入缓存、带原因重试与跨执行去标识缓存命中（`S07`–`S14`） | `ai.validate_script` 规范化 `baton-fake-ai/1` 脚本；`ai.call` 注入非法未找到输出 `{"found": false, "result": "未提及"}`；`ai.call_sequence` 在 `times = 1` 下连续两次抽取 `姓名` 并首次抽取 `身高` 得 `"175"`；`eval.expression` 校验 `{height} <= 2.6` 不成立及空可选字段 `非 ({age} 不高于 150)`；`ai.call` 携带 `previous_problem` 重试（`is_retry = true`）抽取 `身高` 得 `"1.75"`；在执行 `r02`（`inst/person_s1[r02]/height`）上以空脚本 `steps: []` 发起跨执行调用 | 非法输出精确报 `AI_OUTPUT_INVALID`（`0` 缓存写入、`1` 条 `FAILED` 日志）；`姓名` 第 2 次调用直接命中缓存（`cache_hit = true`）；空值取反按 `v9.18` 四值逻辑保持 `"因空不成立"`；携带问题记录重试生成新指纹得 `"1.75"` 并通过求值（`"成立"`）；跨执行 `r02` 剥离实例标识后算出同一 SHA-256 指纹命中预置缓存（`cache_hit = true`），累计 `ai_cache = 3` 条、`ai_call_logs = 6` 条（`1` 条 `FAILED` + `5` 条 `SUCCESS`，其中 `2` 条 `cache_hit = true`） |
| ⑤ 原文引文机械定位（`S15`–`S18`） | `src.locate_quote` 在四字节表情 `🚀` 之后定位唯一引文 `"1.75米"`、全文重复引文 `"身高175厘米"` 及限定子片段 `["src/d1/1~30"]` 内同一引文 | 唯一引文 `"1.75米"` 精确定位为 `src/d1/21~25`；全文重复精确报 `QUOTE_AMBIGUOUS`；限定范围 `src/d1/1~30` 内去重唯一定位为 `src/d1/11~17` |
| ⑥ 字段值与列表项落库、问题状态联动、`G4` 不可变与 `G3` 作废不复用（`S18a`–`S22e`） | `inst.put_field` 写入 `name`、空确认 `age`、带定位出处的 `height`、`is_member` 及两项 `nicknames` 列表；`prob.table_config` 查 14 类问题表；`prob.record` + `append_step` + `resolve` 将缺失 `balance`（`p1`）依次流转为 `交给用户`（`待引导`）与 `记为暂缺`；`inst.complete` 完成 `r01` 后验证 `inst.put_field` 与 `prob.resolve` 的 `G4` 拦截；`inst.void_subtree` 作废子树后重建根实例，并跨 `link`/`src`/`inst`/`prob` 全量读回 | 列表两项自动分配全局唯一标识 `r03`、`r04`；问题流转原子联动字段状态为 `"待引导"` → `"暂缺"`（保存提供人与提供时间）；已完成实例上的 `inst.put_field` 与 `prob.resolve` 均报 `INSTANCE_IMMUTABLE` 并整单回滚（`G4`）；作废子树级联返回 `voided_ids = ["r01", "r03", "r04"]`，重建根实例分配全新标识 `r05`（位置 `inst/person_s1[r05]`，永不复用已作废标识，落实 `G3`）；全部跨层读回 `0` 差异 |

---

## 3. B 部分：演示实例浏览器视觉走查（`http://127.0.0.1:8081`）

严格遵守 `docs/process/review-checklist.md` 第九章全部四条规矩（仅连接绑定 `baton_check_m4_demo` 的 `8081` 演示实例；固定视口 `1440×900`；全程只使用白名单视觉工具 `browser_navigate`、`browser_take_screenshot`、`browser_mouse_click_xy`、`browser_press_key`、`browser_mouse_wheel` 与 `browser_close`，零脚本求值、零控制台/网络面板读取、零按无障碍引用点击控件；每次操作均先凭当次截图核对顶栏演示副标题与屏幕状态；走查截图保存在 `/tmp/baton-m2-playwright/m4-*.png`）：

1. **顶栏标识与构建进度总览 `B1`–`B4` 视觉核对（`m4-01`、`m4-02`）**：
   - 打开 `http://127.0.0.1:8081/#progress`，截图确认顶栏副标题显示 `演示实例：临时库 baton_check_m4_demo（端口 8081）`，顶栏 7 个一级页签依次为 `需求管理`、`概念定义`、`执行`、`AI模型`、`构建进度`、`验证台`、`旧概念（只读）`。
   - **总览栏（`B1`）**：右上角显示 `已完成 46 / 74 步`，计划文件为 `docs/implementation-plan-v14.md`，下一步提示卡指向 `5.0`（`阶段 5：最小抽取闭环`）；阶段表格中 `阶段 0`（`9/9`）、`阶段 1`（`9/9`）、`阶段 2`（`12/12`，`已过里程碑 docs/milestones/stage-2.md`）、`阶段 3`（`5/5`，`已过里程碑 docs/milestones/stage-3.md`）、`阶段 P`（`4/4`）、`阶段 4：运行底座`（`7/7`）全部显示绿色 `已完成`。
   - **各层能力汇总（`B2`）与阶段步骤列表（`B3`–`B4`）**：第 1–6 层依次展示 `6`、`5`、`3`、`14`、`7`、`23` 个能力（第 6 层 `6 运行原子` 对应 `582` 个用例，来源步骤徽章完整列出 `4.1`、`4.2`、`4.3`、`4.4`、`4.5`、`4.6`；第 7–9 层显示 `尚无能力`）；展开 `阶段 4：运行底座` 后，`4.0`–`4.6` 共 7 步简称、一句话交付摘要、所属层与用例数完整呈现。
2. **步骤 `4.6` 详情（`B5`）、步内用例运行与 `src.locate_quote` 正反向“去试”联动（`m4-06c`～`m4-11`）**：
   - 点击进入 `4.6 · 出处定位` 详情页，核对一句话摘要、计划定义原文、`TC-SRC-LOC` 用例组表格、`F1 原文引文机械定位与素材位置生成` 的 5 条典型试验（`TC-SRC-LOC-002`、`005`、`009`、`015`、`020`）及底部 3 条“这一步不做的事”；
   - 点击右上角 `运行这一步的全部用例`，视野顶部弹出绿条 `已完成本步全部用例运行（共 1 个用例组，39 个用例：39 个通过，0 个失败）。`，顶栏与各条试验徽章同步变为绿色 `通过`；
   - 点击 `TC-SRC-LOC-002` 的 `去试` 按钮，自动切至 `验证台` 页签选中第 6 层 `src.locate_quote`，手动试验区显示 `已带入用例 TC-SRC-LOC-002 的输入`、下方列表高亮 `TC-SRC-LOC-002`，且能力头部准确展示 **`B6` 反向标注** `构建进度归属：来自 4.6 · F1 原文引文机械定位与素材位置生成`；点击 `运行试验`，结果树与格式化 JSON 精确返回 `position: "src/d1/30~35"`（`start: 30, end: 35, quote: "月底对账耗时"`）；点击 `来自 4.6 · F1 ...` 归属胶囊，精准跳回 `#progress/4.6`。
3. **步骤 `4.5` 详情（`B5`）、步内 `80/80` 运行与跨执行去标识缓存命中试验（`m4-14`～`m4-19`）**：
   - 打开 `4.5 · AI 调用框架` 详情页，核对 `F1`–`F4` 四个交付功能与“这一步不做的事”；点击 `运行这一步的全部用例`，弹出绿条 `已完成本步全部用例运行（共 1 个用例组，80 个用例：80 个通过，0 个失败）。`；
   - 点击 `F3` 下 `TC-AI-053`（跨执行 `r01` vs `r02` 剥离实例标识后指纹相同命中缓存）的 `去试` 按钮，自动跳至 `验证台` 第 6 层 `ai.call_sequence`（头部同时展示 `4.5 · F3` 与 `4.5 · F4` 两条 `B6` 归属胶囊）；点击 `运行试验`，核对 `results[0]`（`cache_hit: false`）与 `results[1]`（`cache_hit: true`）算出相同的 64 位十六进制指纹 `ee1bf7b0ca121ffac3851500ddb59827a4af46d3d4fba5ba6def58839213ae69`。
4. **验证台全量 `2150/2150` 回归与构建进度跨页统计同步（`m4-20`、`m4-22`）**：
   - 点击验证台左栏顶部 `全部运行`，弹出绿条 `本节点回归完成（全部已注册能力）：共 2150 个用例，2150 个通过、0 个失败。`；切回顶栏 `构建进度` 页签，`各层能力汇总` 第 1–6 层全部同步变为绿色 `通过 323/323`、`通过 238/238`、`通过 548/548`、`通过 301/301`、`通过 158/158`、`通过 582/582`。
   - 走查结束后采集 `baton_check_m4_demo` 整库 31 张表快照（`demo_db_after_walkthrough.json`），确认验证台沙盒运行与手动试验未对演示主库产生任何脏写；全部功能与规范核对项 `100%` 符合预期（`0` 项功能错误；4 项非阻塞视觉与交互细节归入第 4.3 节）。

---

## 4. C 部分：阶段 P 与阶段 4 复盘材料与结论

### 4.1 规范核查

1. **阶段 4 全链路未发现新的规范漏洞（无需修改规范文件）**
   - **材料**：步骤 `4.0` 首次调研上报的三项规范细化点（相对时间跨单位公历对日比较、空单个值参与运算的“因空不成立”四值逻辑与可选空字段跳过自身校验、取值待定运行时类型冲突判“定义失败”及新增 `D3` 生成期重查）已在进入阶段 4 实现前由用户拍板升版至 `docs/meta-logic-v9.18.md`（`DEC-20261220-01`）。此后经过 `4.0`（`6` 组 `582` 个新增用例、全仓 `2150` 例、`1730` 个覆盖格 `0` 空格）、`4.1`–`4.6` Java/SQL/求值/AI 契约实现、A2 `42` 步端到端双算核对与 B 页面走查，素材位置码点语义（`一、3`）、实例唯一标识与不可变/不复用机制（`五、2`、`G1`–`G4`）、四值求值（`五、6`–`7`）、14 类问题表与字段状态联动（`五、11`、`16`）及 AI 调用契约/留痕/去实例标识缓存（`六`）完全闭合自洽。
   - **结论**：规范保持 `v9.18` 不变，无需修改规范文件，待用户审阅本报告确认后可直接续排并进入阶段 5（最小抽取闭环）。

### 4.2 运行期间非阻塞观察（`observations.md`）复盘处置

对运行目录 `/Users/miao/baton-runs/20261221-085539/observations.md` 自动汇总的全部审查 `NON_BLOCKING` 观察项逐类复核结论如下：

1. **`P.1a` 核对程序观察项（共 10 条，含方案措辞观察 3 条、补缺与实现细节观察 7 条）**：
   - `简称仅在超过 30 字真正截断时加“…”`、`数组字符串元素非空白校验`、`额外识别 UTF-32 BE BOM 仍归入单条 R1`、`T2 顶栏 HTML 白名单提取器拒绝不规范标签`：均符合白名单从严与 `CaseFileReader` 一致性原则，保持不变；
   - `T3 测试方法核对器只认唯一同名 @Test 方法（不认 @ParameterizedTest）`：`P.1b` 及后续全部接口试验均已指向唯一 `@Test` 方法并通过真实仓库 `T1`–`T4`，无需放宽；
   - `DeliveryNoteReader 先整文件读入字节再检查 256 KiB 上限` 及 `严格 UTF-8 解码辅助方法分散在多处`：不影响核对结果与安全性（仓库内交付说明仅数 KB），记作后续代码清理候选项，不在当前阶段做计划外改动。
2. **`4.0` 运行回报文字心算笔误观察（1 条）**：
   - `07-fix-r1-s2.report.md` 叙述段落将阶段 4 六组用例合计心算误写为 `578`（同篇分项明细、`coverage.md` 与 `casecheck.py` 实测均为精确的 `82 + 164 + 94 + 123 + 80 + 39 = 582` 条、全仓 `2150` 条）：仓库内所有文件与提交零差错，无需修改。

### 4.3 页面体验观察（本次视觉走查记录的 4 项非阻塞细节）

1. **计划步骤“做什么”在括号内先出现中文冒号时，简称在括号内截断留下未闭合左括号**
   - **材料**：在 `#progress` 总览“下一步”卡片与阶段 5 步骤列表中，步骤 `5.0` 的计划原文为 `本阶段测试用例设计与评审（运行场景：素材 + 定义 + 假 AI 脚本 → 期望的实例树、问题、状态）`，因 `PlanReader` 严格按 `docs/design/build-progress.md` 第二节规则“有中文冒号 `：` 时取第一个 `：` 之前的部分”提取简称，截出 `本阶段测试用例设计与评审（运行场景`（截图 `m4-01-progress-overview.png`）。
   - **出处**：`docs/design/build-progress.md` 第二节、`PlanReader.java`、截图 `m4-01-progress-overview.png`。
   - **结论**：实现与当前设计文档规则完全一致，且下方紧跟完整计划原文不影响阅读；若日后希望兼顾括号配对，可在页面体验收尾步经设计更新改为“只取括号外的首个顶层中文冒号”。

2. **构建进度阶段步骤表窄列状态徽章折行，以及长标题试验卡 `去试` 按钮换到次行左侧**
   - **材料**：在 `阶段 4：运行底座` 展开表中，右侧窄列徽章 `已完成` 与 `6 运行原子` 折成两行（`已完` / `成`、`6 运行原` / `子`，截图 `m4-02-progress-stage4-full.png`）；在 `#progress/4.5` 的 `F3` 试验卡片中，当单条试验标题较长时（如 `TC-AI-044`、`TC-AI-048`、`TC-AI-053`），顶行 flex 容器换行后蓝色 `去试` 按钮落到第二行左端而非固定靠右（截图 `m4-14b-step-4.5-full.png`、`m4-16-step-4.5-f3-viewport.png`）。
   - **出处**：`web/styles.css`、`web/progress.js`。
   - **结论**：不影响点击与可读性；与阶段 3 复盘第 4.2 节第 2 条同类，留待后续页面样式收尾时统一为短状态胶囊补充 `white-space: nowrap` 并将试验卡头部改为左右双栏弹性布局。

3. **从长列表滚动位置点击进入步骤详情 `#progress/<step>` 时未自动回到顶部**
   - **材料**：在 `#progress` 主视图向下滚动至 `阶段 4` 底部点击 `4.6` 进入详情视图时，浏览器保持原窗口纵向滚动偏移，首屏直接落在 `F1` 试验列表中部，需向上滚动才能看到顶部的 `← 返回总览` 与 `运行这一步的全部用例` 头部栏（截图 `m4-06-step-4.6-drawer.png` vs `m4-07-workbench-src-locate-quote-vp.png`）。
   - **出处**：`web/progress.js`。
   - **结论**：不阻塞操作；后续优化页面体验时可在主视图与步骤详情子视图切换后补充 `window.scrollTo(0, 0)`。

4. **已在 `#progress/4.6` 详情内直接手工修改地址栏 hash 为 `#progress/4.5` 时未重新加载目标步骤**
   - **材料**：页面内通过步骤行按钮、`← 返回总览`、`B6` 归属胶囊跳转以及带完整地址初次加载 `#progress/4.5` 均完全正常；仅当已在 `#progress/4.6` 详情视图内直接将浏览器地址栏 hash 改为 `#progress/4.5` 时，未触发同页签下的步骤切换（截图 `m4-12-step-4.5-top.png` vs `m4-14-step-4.5-direct.png`）。
   - **出处**：`web/app.js`、`web/progress.js` 的 `hashchange` 监听分支。
   - **结论**：常规页面点击导航均正常；后续可在 `hashchange` 中当同处于 `progress` 页签且子路径 `<stepId>` 变化时触发 `loadStepDetail(stepId)`。

### 4.4 自动推进流程复盘与阶段 5 预防经验

1. **方案增量修订、禁写行号与额度回退补全后，阶段 4 连续 5 个代码步零返工一次合入**
   - **材料**：阶段 P 初期针对 `P.1` 暴露的问题落地了四项框架与流程改进——① 额度回退白名单补齐 `"third-party usage limit reached"`，并将 `P.1` 拆为 `P.1a`/`P.1b`、方案第 2 版起在上一版上增量修订且复审对照上一版与上一轮意见（`DEC-20261221-01`）；② 方案修订上限提高到 3 轮（`DEC-20261221-02`）；③ 支持 `--grant-plan-round <DEC-...>` 按决定批准多给一轮，并禁止方案引用代码行号以消除行号漂移阻塞（`DEC-20261221-03`）。进入阶段 4 后，除 `4.0` 因实施者个人额度耗尽暂停一次并在恢复后一次续跑合入外，`4.1`–`4.6` 全程无人值守连续合入，其中 **`4.2`、`4.3`、`4.4`、`4.5`、`4.6` 连续 5 个实现步全部在 `round 0`（`0` 轮代码返工）一次通过 `VERIFY_SUITE` 与 `VERIFY_IMPL`**。
   - **结论**：保持当前自动推进框架各项白名单护栏与提示词机制不变。

2. **阶段 5（最小抽取闭环，`5.0`–`5.9`）推进预防要点**
   - **用例组按步骤拆分与 `allow_paths` 通配放行**：阶段 5 包含 `5.1`（执行器骨架）、`5.2`（值字段）、`5.3`（复合字段）、`5.4`（列表与引用）、`5.5`（类型校验）、`5.6`（重新生成）、`5.7`（按值渲染 `TC-RENDER`）、`5.8`（还原检查）共 8 个内核/单元步骤及 `5.9`（执行查看页）。续排阶段 5 队列时，`5.0` 的 `allow_paths` 应配置为 `["docs/tests/**", "server/src/test/resources/lang/TC-RUN*.json", "server/src/test/resources/lang/TC-RENDER*.json"]`，以便 `5.0` 按“一个用例组只属于一步”原则将 `TC-RUN` 拆分为与 `5.1`–`5.6`、`5.8` 一一对应的 `TC-RUN-*.json` 子组及 `TC-RENDER.json`，沿用阶段 4 已验证成熟的分步状态契约做法。
   - **`5.2` 真模型适配器与自动化无头测试边界**：计划 `5.2` 验收列有“TC-RUN 值字段用例通过；真模型手动跑一次”，而计划第二节第 1.2 条与 `AGENTS.md` 规定自动化测试一律使用确定性假 AI 脚本、真模型只在里程碑时手动跑。因此在阶段 5 自动推进期间，`5.2` 实现注入 `AiRuntimeService` 的真实模型后端适配器（复用现有 `AiClient` / `AiService`）并通过单测与假 AI 用例验收，不在无头流水线中发起外部网络真模型请求；真模型端到端手动调用统一放到 `milestone-5` 隔离临时库演示实例上验证把关。
