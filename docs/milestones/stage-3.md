# 阶段 3（链接与执行计划）里程碑验证与复盘记录

- **基线提交**：`e48cfe476fbd3857fb30cfb253ba4528017c39ff638ce7d4f38790c3989eb32a`（`feat(ui): 实现执行页签、执行计划七项结构化查看与冒烟测试 (step 3.4)`）
- **关联需求单**：`REQ-20261218-002`（阶段 3 里程碑验证与复盘及阶段 4 自动推进衔接）
- **验证日期**：`2026-12-18`
- **规范与计划依据**：`AGENTS.md` 第 5 节指定的规范文件（当前为 `docs/meta-logic-v9.17.md`，五、1–3、五、4、五、7–8、五、10–12、五、15–16、七 V2/V3/V6/V9/V10）与实施计划文件（当前为 `docs/implementation-plan-v12.md`，第三节阶段 3 里程碑“对样例集的入口类型生成执行计划，在页面上逐项核对”、第四节 2.11 与 3.0–3.4、第八节第 7 条）、`docs/process/review-checklist.md` 第九章、`docs/process/decisions.md`（`DEC-20261216-02`、`DEC-20261217-01`、`DEC-20261217-02`、`DEC-20261218-01`）

---

## 1. 环境与隔离

### 1.1 离线归档构建、双临时库实例与正式库零触碰护栏

1. **离线归档构建（不触碰主仓库构建产物）**：
   - 将基线提交 `e48cfe4` 源码通过 `git archive` 解出至 `/tmp/baton-m3-check/src-e48cfe4`，独立打包产出 `/tmp/baton-m3-check/src-e48cfe4/server/target/baton-0.0.1-SNAPSHOT.jar`：
     `SHA-256 = 2f6d35bdb1a1fee9f9b9725e459b4abaca01853198cf12eea1f78886a4a3cc90`
   - 主仓库工作区与 `server/target/` 在整个里程碑验证前后完全未触碰。

2. **两个独立临时库与两个非 `8080` 临时实例**：
   - **核对实例（A2）**：端口 `18083`（`PID 78137`），绑定独立临时库 `baton_check_m3_auto`（Flyway 自动执行 `V1`–`V8` 共 `8` 条迁移至 `V8__run_plan_schema.sql`，`success = 1`）；完成 A2 全量验证后立即终止并执行 `DROP DATABASE baton_check_m3_auto`。
   - **演示实例（B）**：端口 `8081`（`PID 78253`），绑定独立临时库 `baton_check_m3_demo`（Flyway 自动执行 `V1`–`V8` 共 `8` 条迁移至 `v8`）及专用演示静态资源目录 `/tmp/baton-m3-check/web-demo`；完成 B 页面走查与 `04-compare` 双层比对后立即关闭浏览器、终止进程并执行 `DROP DATABASE baton_check_m3_demo`。

3. **正式库 `baton` 全程 21 张表只读对账与零变化证明**：
   - 里程碑验证全程正式服务 `8080`（`PID 69036`）保持只读未触碰；在准备前基线（`prod_db_before.json`）、A2 完成后（`prod_db_after_a2.json`）、页面走查与 `04-compare` 比对时（`prod_db_after_compare.json`）、临时库清理后（`prod_db_after_cleanup.json`）四次采集正式库 `baton` 全部 21 张表的 `COUNT(*)` 与 `CHECKSUM TABLE`，四次快照逐表逐字完全一致（`0` 差异），`flyway_schema_history` 最后一条始终为 `V8__run_plan_schema.sql`（`installed_rank = 7, version = 8, checksum = -220410091, success = 1`）：

| 表名 | 准备前基线（行数 / `CHECKSUM`） | A2 完成后 | 走查与比对后 | 临时库清理后 |
|---|---|---|---|---|
| `ai_call_log` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `ai_model_instance` | `12` / `2891657002` | `12` / `2891657002` | `12` / `2891657002` | `12` / `2891657002` |
| `ai_provider_config` | `7` / `16339209` | `7` / `16339209` | `7` / `16339209` | `7` / `16339209` |
| `concept_definition` | `2` / `1598403940` | `2` / `1598403940` | `2` / `1598403940` | `2` / `1598403940` |
| `concept_element` | `9` / `45522115` | `9` / `45522115` | `9` / `45522115` | `9` / `45522115` |
| `concept_version` | `2` / `197617708` | `2` / `197617708` | `2` / `197617708` | `2` / `197617708` |
| `flyway_schema_history` | `7` / `1087676213` | `7` / `1087676213` | `7` / `1087676213` | `7` / `1087676213` |
| `requirement` | `118` / `3660471739` | `118` / `3660471739` | `118` / `3660471739` | `118` / `3660471739` |
| `run_execution` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_ident` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
| `run_plan` | `0` / `0` | `0` / `0` | `0` / `0` | `0` / `0` |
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

   - 清理完成后当次 `lsof -nP -iTCP -sTCP:LISTEN | grep -i java` 确认全机仅 `8080`（`PID 69036`）一个 Java 监听进程；`SHOW DATABASES LIKE 'baton_check_%'` 输出为空。

### 1.2 演示页面唯一差异证明（`web-demo.diff`）

`/tmp/baton-m3-check/web-demo` 相对 `e48cfe4` 归档源码 `web/` 的递归 `diff -ruN`（保存在 `/tmp/baton-m3-check/state/web-demo.diff`）证明仅修改了顶栏副标题一行：

```diff
diff -ruN /tmp/baton-m3-check/src-e48cfe4/web/index.html /tmp/baton-m3-check/web-demo/index.html
--- /tmp/baton-m3-check/src-e48cfe4/web/index.html	2026-12-18 12:01:30
+++ /tmp/baton-m3-check/web-demo/index.html	2026-12-18 14:10:03
@@ -12,7 +12,7 @@
     <div class="topbar-left">
       <div>
         <h1>Baton 控制台</h1>
-        <p class="subtitle">需求固化追踪、概念定义拆解与 AI 模型调用管理（数据源：MySQL <code>baton</code> 库）</p>
+        <p class="subtitle">演示实例：临时库 baton_check_m3_demo（端口 8081）</p>
       </div>
       <nav class="tab-nav">
         <button type="button" class="tab-btn active" data-tab="requirements">需求管理</button>
```

---

## 2. A 部分：机械核对

### 2.1 A1 计划对账（步骤 `2.11` 与 `3.0`–`3.4`）

阶段 2 收尾体验修正步骤 `2.11` 及阶段 3 全部 5 个计划步骤（`3.0`–`3.4`）均由自动推进框架在全套验证（`VERIFY_SUITE`）与独立审查（`VERIFY_IMPL`）通过后快进合入 `main`，且在运行目录 `20261217-112424` 中未留下任何待处理的 `observations.md` 非阻塞遗留问题：

| 步骤 | 计划验收要求 | 合入提交（关联需求单 / 决定） | 对应测试类 / 用例组 / 迁移与工具 | 实测数字与出处（取自各步 `05b-suite-r*.json`、`08-merge-stage3.json` 及当前 `main`） |
|---|---|---|---|---|
| `2.11` 页面体验修正（阶段 2 复盘 11 条） | `./bin/check.sh` 通过；11 条各有冒烟断言；页面设计文档补上对应目标与区块 | `cd21fb2`、`67f70b2`（`REQ-20261216-012`） | `ConsoleSmokeTest`、`docs/design/type-library-pages.md` | 合入时 `./bin/check.sh` 两段 Surefire 分别为 `1634` + `20`（`ConsoleSmokeTest` 由 `9` 增至 `20`，逐条覆盖 11 项体验断言）、`@Tag("mysql")` `15` 项、`casecheck` 与验证台根节点 `1410/1410` 全部通过（`0` 轮代码修正） |
| `3.0` 阶段 3 测试用例设计与评审 | 覆盖矩阵没有空格 | `d4fb677`、`2efb091`、`64cf0ce`、`3857971`（`REQ-20261217-004`；后续 `292027f`、`7259aaa` 对应 `REQ-20261217-007` / `DEC-20261217-02`；框架双口径对应 `REQ-20261217-005` / `DEC-20261217-01`） | `TC-LINK-EXEC.json`（`68` 例）、`TC-LINK.json`（`38` 例）、`TC-PLAN.json`（`52` 例）、`reference_link.py`、`casecheck.py`、`docs/tests/coverage.md` | 新增 `3` 个用例组共 `158` 例，全仓增至 `18` 组 `1568` 例、覆盖矩阵 `1513` 格、`0` 空格、18 个已定稿样例类型链接与计划参考核对全过；合入时双口径核对 `casecheck = 1568`、验证台已注册 `1410/1410` 通过 |
| `3.1` 执行记录与全局标识生成器 | `TC-LINK` 中执行记录的用例（`TC-LINK-EXEC`）通过 | `3e1a101`（`REQ-20261217-006`、`DEC-20261217-02`） | `V7__run_ident_and_execution_schema.sql`、`TC-LINK-EXEC.json`、`RunExecutionMigrationTest`、`LinkStateTest`、`RunExecutionConstraintVerification`、`MySqlLinkExecutionTest` | 合入时 `./bin/check.sh` 两段 Surefire `1709` + `20`、`@Tag("mysql")` `17` 项、Flyway 升至 `v7`、验证台已注册增至 `1478/1478`（`1410 + 68`）通过（`0` 轮代码修正） |
| `3.2` 链接：解析依赖树、L1、L2 与链接问题生成 | `TC-LINK` 全部通过 | `13d8296`（`REQ-20261217-008`） | `TC-LINK.json`、`DependencyTreeResolverTest`、`MySqlLinkExecutionTest` | 合入时 `./bin/check.sh` 两段 Surefire `1755` + `20`、`@Tag("mysql")` `18` 项、验证台已注册增至 `1516/1516`（`1478 + 38`）通过（`0` 轮代码修正） |
| `3.3` 执行计划生成与随执行保存 | `TC-PLAN` 全部通过 | `b68f1a2`（`REQ-20261217-009`、`DEC-20261216-02`） | `V8__run_plan_schema.sql`、`TC-PLAN.json`、`RunPlanMigrationTest`、`ExecutionPlanTest`、`MySqlLinkExecutionTest` | 合入时 `./bin/check.sh` 两段 Surefire `1816` + `20`、`@Tag("mysql")` `20` 项、Flyway 升至 `v8`、验证台已注册收敛至 `1568/1568`（`1516 + 52 == casecheck 1568`）全部通过（`0` 轮代码修正） |
| `3.4` 页面：查看执行计划 | `./bin/check.sh` 通过 | `f0af7ef`、`fa15832`、`e48cfe4`（`REQ-20261217-010`、`REQ-20261218-001`、`DEC-20261218-01`） | `ExecutionPlanControllerTest`、`ExecutionPlanConcurrencyTest`、`ConsoleSmokeTest`、`docs/design/execution-plan-api.md`、`docs/design/execution-plan-pages.md` | 合入与当前 `main` 上：`./bin/check.sh` 两段 Surefire `1825` + `21`（零失败、零跳过）、`@Tag("mysql")` `21` 项、`casecheck` 与验证台根节点 `1568/1568` 全部通过（`0` 轮代码修正） |

### 2.2 A2 全样例集 18 个入口类型执行计划生成与参考实现比对（`18083` / `baton_check_m3_auto`）

在隔离实例 `18083`（`baton_check_m3_auto`，工作目录 `/tmp/baton-m3-check/src-e48cfe4`）运行 `/tmp/baton-m3-check/run_a2_and_start_demo.py`（完整报告保存在 `/tmp/baton-m3-check/auto/a2_report.json`）：

1. **验证台根节点同源回归与库表守恒**：`POST /api/workbench/run {"nodeId":"root"}` 返回 `totalCases = 1568, passedCases = 1568, failedCases = 0`，运行前后 `baton_check_m3_auto` 全部 `21` 张表 `COUNT(*) + CHECKSUM TABLE` 完全不变。
2. **导入并定稿两份样例设计包**：经 `/api/type-library/designs/import/preview` → `/import` → `/finalize` 定稿 `samples.json`（`语言样例集·构件样例`，`12` 个类型）与 `goal.json`（`语言样例集·目标拆解`，`6` 个类型），全库共 `32` 个类型（`14` 个内置 + `18` 个已定稿 `@1`）。
3. **18 个已定稿静态类型逐一与 `reference_link.py` 三重严格比对（`0` 差异）**：对全部 18 个已定稿版本依次调用 `POST /api/executions/preview`、`POST /api/executions/prepare`（携带 `expected_preview`）与 `GET /api/executions/plan`，将依赖树清单 `dependencies`、执行标识分配（`r01`–`r18`，`root_instance_id == execution_id`）、结构化 `plan`（含全部对象键序与条件子键）及 2 空格缩进规范文本 `plan_json` 与 `reference_link.py` 逐字节比对，18 份计划全部 `100%` 一致：

| 序号 | 执行标识 | 入口类型版本 | 名称 | 静态类型数 | 动态槽位数 | 依据参数合计数 | 字段合计数 | 校验合计数 | 可能递归点数 | 重生依赖边数 | `plan_json` 字节数 | `plan_json` `SHA-256` 前 16 位 | 与 `reference_link.py` 比对 |
|---:|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|---|
| 1 | `r01` | `def/goal/effect@1` | 作用 | 2 | 2 | 3 | 8 | 4 | 0 | 4 | 7568 | `a37b644e93a600c3` | 逐字节一致 |
| 2 | `r02` | `def/goal/goal@1` | 目标 | 6 | 3 | 4 | 21 | 8 | 2 | 8 | 16964 | `94dfa84c681d555a` | 逐字节一致 |
| 3 | `r03` | `def/goal/indicator@1` | 指标 | 1 | 1 | 1 | 2 | 0 | 0 | 1 | 1674 | `9a9c6aa9a0fe6d6f` | 逐字节一致 |
| 4 | `r04` | `def/goal/resource@1` | 资源 | 1 | 0 | 0 | 3 | 2 | 0 | 0 | 2389 | `13d07a4ae78b63e3` | 逐字节一致 |
| 5 | `r05` | `def/goal/restriction@1` | 限制 | 1 | 0 | 0 | 2 | 2 | 0 | 0 | 2018 | `531ff17f96d32a6b` | 逐字节一致 |
| 6 | `r06` | `def/goal/scenario_effect@1` | 场景作用 | 3 | 3 | 4 | 12 | 4 | 1 | 7 | 10869 | `5e83cca72097c704` | 逐字节一致 |
| 7 | `r07` | `def/sample/basic/person@1` | 人 | 1 | 0 | 0 | 7 | 7 | 0 | 0 | 5778 | `1ca113ff9fda133c` | 逐字节一致 |
| 8 | `r08` | `def/sample/chain/appraisal@1` | 评审 | 6 | 0 | 9 | 31 | 24 | 0 | 9 | 26282 | `0584b47c0c451cc7` | 逐字节一致 |
| 9 | `r09` | `def/sample/dyn/event@1` | 事件 | 2 | 1 | 0 | 12 | 7 | 2 | 4 | 10381 | `7c1ade36478f02a7` | 逐字节一致 |
| 10 | `r10` | `def/sample/dyn/metric@1` | 度量 | 1 | 2 | 0 | 4 | 5 | 0 | 1 | 5449 | `61000ef6d65a669e` | 逐字节一致 |
| 11 | `r11` | `def/sample/dyn/review@1` | 复核 | 2 | 2 | 0 | 7 | 6 | 0 | 2 | 7928 | `87829e2096b1b333` | 逐字节一致 |
| 12 | `r12` | `def/sample/list/team@1` | 团队 | 2 | 0 | 0 | 12 | 11 | 0 | 2 | 9889 | `73f5a7e8e767a919` | 逐字节一致 |
| 13 | `r13` | `def/sample/param/milestone@1` | 里程碑 | 3 | 0 | 5 | 15 | 11 | 0 | 3 | 12294 | `0de5d66855ac2f37` | 逐字节一致 |
| 14 | `r14` | `def/sample/param/portfolio@1` | 项目集 | 6 | 0 | 8 | 30 | 23 | 0 | 9 | 25309 | `1d5393ee9a2ef17f` | 逐字节一致 |
| 15 | `r15` | `def/sample/param/project@1` | 项目 | 5 | 0 | 8 | 28 | 23 | 0 | 8 | 24071 | `06c6ed3c444d6a2f` | 逐字节一致 |
| 16 | `r16` | `def/sample/param/task@1` | 任务 | 2 | 0 | 2 | 11 | 8 | 0 | 1 | 8430 | `4278d8cbaec91cf6` | 逐字节一致 |
| 17 | `r17` | `def/sample/recursion/outline@1` | 大纲 | 1 | 1 | 0 | 3 | 0 | 1 | 1 | 2592 | `9a935a818d96a56c` | 逐字节一致 |
| 18 | `r18` | `def/sample/time/schedule@1` | 日程 | 1 | 0 | 0 | 7 | 7 | 0 | 0 | 5932 | `f0cde7f36c1dcd31` | 逐字节一致 |

4. **防覆盖确认依据、`L1`、`V9` 与 `G3` 护栏实测**：
   - `POST /api/executions/preview {"entry_type":"def/goal/goal@99"}` 返回 `HTTP 200`（`linked: false, outcome: "执行未开始"`，精确报 `L1 版本不可用`），`run_ident` 行数保持 `18`（零标识消耗）；
   - 将 `def/goal/indicator@1` 标为不再推荐后，持旧预览依据请求 `POST /api/executions/prepare` 精确返回 `409 PLAN_PREVIEW_STALE` 且 `run_ident` 行数保持 `18`；调用 `POST /api/type-library/versions/delete` 删除 `def/goal/goal@1` 返回 `409 VERSION_CANNOT_DELETE`（`V9`）；而标为不再推荐前已保存的 `r02`（`def/goal/goal@1`）经 `GET /api/executions/plan` 读回的 `plan_json` 仍与原快照逐字节一致（`deprecated: false`，证明原样读取 `run_plan.plan_json`，不随当前类型库重算）；
   - 持过期状态依据作废 `r02` 返回 `409 EXECUTION_STATE_CHANGED`；持真实最新状态依据作废 `r02` 返回 `200`（`已结束 / 已作废`），作废后 `GET /api/executions/plan?execution_id=r02` 仍逐字节返回原快照（`V9`），重复作废返回 `409 EXECUTION_ALREADY_ENDED`；刷新预览后再次准备执行分配标识为 `r19`（不复用已作废标识，严格满足 `G3`）；
   - 请求体夹带测试专用 `"state"` 键精确返回 `400 FORMAT_KEY_UNKNOWN`。

---

## 3. B 部分：演示实例浏览器视觉走查与双层比对

### 3.1 `baton-demo-browser` 视觉模式页面走查（`http://127.0.0.1:8081`）

严格遵守 `docs/process/review-checklist.md` 第九章全部四条规矩（仅连接绑定 `baton_check_m3_demo` 的 `8081` 演示实例；固定视口 `1440×900`；全程只使用白名单视觉工具 `browser_navigate`、`browser_take_screenshot`、`browser_mouse_click_xy`、`browser_mouse_wheel`、`browser_type`、原生 `<select>` 的 `browser_select_option` 例外与 `browser_close`，零脚本求值、零控制台/网络面板读取、零按引用点击普通按钮；每次写入前均先凭当次截图核对顶栏副标题与屏幕预期）：

1. **顶栏标识与跨页签正向跳转核对**：
   - 打开 `http://127.0.0.1:8081/#concepts`，截图确认顶栏副标题显示 `演示实例：临时库 baton_check_m3_demo（端口 8081）`，顶栏 6 个一级页签依次为 `需求管理`、`概念定义`、`执行`、`AI模型`、`验证台`、`旧概念（只读）`，类型总表显示 `显示 32 / 32 个类型`。
   - 点击进入 `目标 def/goal/goal`（`已定稿`、`当前查看 @1`）详情，点击右上角 `预览执行计划` 按钮，自动切至 `#executions` 页签并完成 `def/goal/goal@1` 只读链接校验与计划预览。
2. **`baton-plan/1` 全部七项内容逐项视觉核对与准备执行（`r01`）**：
   - 在 `def/goal/goal@1` 预览视图逐屏核对：横幅显示 `链接校验通过（入口 def/goal/goal@1，依赖树共 6 个已定稿静态类型）`；总览栏显示 `baton-plan/1`、`依赖树静态类型 6 个`、`动态类型定义槽位 3 个`、`按类型执行安排 6 份`；
   - **第 ① 项（静态类型清单，`D1`）**：列出 `effect@1`、`goal@1`（带 `入口类型` 徽章）、`indicator@1`、`resource@1`、`restriction@1`、`scenario_effect@1` 共 6 项，锁定版本均为 `@1`，推荐状态均为 `正常`；
   - **第 ② 项（动态类型槽位与 `D2` 预解析传参）**：完整展示 `effect@1#expected`（`值类型定义`，`共 0 处使用` 空态）、`indicator@1#value_form`（`值类型定义`，被 `effect@1#current` 直接路径使用）、`scenario_effect@1#scene_structure`（`复合类型定义`，被 `scenario_effect@1#scene` 直接路径使用）；
   - **第 ③–⑦ 项（按静态类型展开的执行安排）**：在 `effect@1` 与 `goal@1` 卡片中逐项核对了依据参数 `按引用` 徽章（`$beneficiaries`、`$observables`）、`S4` 字段顺序链与三种填写方式（`选择`、`运行时确定`、`抽取`）及 `dynamic_source`、表达式字段校验/类型校验由 `系统` 判定及锚定字段/前置条件、`goal@1#scenario_effects` 的 `静态类型重入` 可能递归点，以及 `引用` / `传参` / `动态类型` 三种重新生成依赖边；
   - 核对顶栏演示副标题与屏幕预期无误后，输入环节标识 `goal_main` 点击 `生成并保存执行计划`，自动跳入 `执行 r01` 详情，视野内弹出绿条 `已生成并保存执行 r01（环节 goal_main，入口 def/goal/goal@1）的执行计划。`，元数据明确显示 `r01 (inst/goal_main[r01])` 与 `快照来源：原样读取自 run_plan.plan_json（V9 固化保留，不随当前类型库重算）`。
3. **`L1` 阻塞展示、原生 `<select>` 选择、防盲交提示、自然语言 `AI` 校验与原始 JSON 核对（`r02`、`r03`）**：
   - 返回列表清空预览后，输入 `def/goal/goal@99` 预览，页面展示红框 `链接校验未通过（结局：执行未开始，共 1 处问题）` 及 `[L1] 版本不可用 | def/goal/goal@99 | 设计 | 执行未开始`，准备执行栏隐藏、列表记录数不变；
   - 按原生下拉框四步规程在 `候选版本` 选择 `def/sample/param/portfolio@1`，预览通过（6 个静态类型、`dynamic_slots: []` 空态）并核对屏幕预期后，以环节 `portfolio_s1` 生成保存 `r02`；
   - 返回主视图将入口输入框改为 `def/sample/time/schedule@1`（尚未点预览），页面立即弹出黄条 `入口类型已改动，请重新点击“预览执行计划”后再保存` 并将 `生成并保存执行计划` 按钮禁用；重新点击预览通过后以环节 `schedule_s1` 生成保存 `r03`，在 `r03` 详情中核对 `all_day`（布尔可枚举）填写方式为 `选择`、`#end_at/字段校验1`（表达式）由 `系统` 判定、`#remind/字段校验1`（自然语言）由 `AI` 在 `内容通过类型检查之后` 判定，并展开底部 `查看原始规范 JSON（baton-plan/1）` 核对 2 空格缩进原文。
4. **作废执行弹窗、`V9` 快照保留与反向类型跳转核对**：
   - 在 3 条记录列表中点击 `r02` 的 `作废执行`，弹窗自动将焦点移入内部，底栏操作按钮固定首屏可见，确认依据卡片准确展示 `r02` / `portfolio_s1` / `def/sample/param/portfolio@1` / `已就绪` 及 `G3`、`V9` 说明；填入取代执行 `r03`、核对顶栏演示副标题与预期后点击 `确认作废执行`，主列表弹出 `已将执行 r02 作废（由 r03 取代）。`，`r02` 状态变为 `已结束` / `已作废`（`取代: r03`）且行内 `作废执行` 按钮消失；
   - 点击已作废 `r02` 的 `查看计划`，确认 `baton-plan/1` 全部 6 个静态类型执行计划快照仍完整原样保留可读（`V9`）；点击计划表中的 `def/sample/param/project@1` 按钮，精准切回 `概念定义 -> 类型浏览` 打开 `项目 def/sample/param/project`（`当前查看 @1`）详情。
   - **走查核对结论**：全部功能与规范核对项 `100%` 符合预期（`0` 项功能错误；2 项微小视觉排版观察归入第 4.2 节）。

### 3.2 演示库 HTTP + SQL 与参考实现双层比对（`04-compare`）

执行 `/tmp/baton-m3-check/compare_and_cleanup.py`（报告保存在 `/tmp/baton-m3-check/state/04_compare_report.json`），在 `reference_link.py` 中回放页面走查执行的全部 4 次写操作（`prepare goal_main` → `prepare portfolio_s1` → `prepare schedule_s1` → `void r02 superseded_by=r03`），与 `8081` 演示库做双层严格比对：

- **HTTP 层**：`GET /api/executions` 返回 `["r03", "r02", "r01"]`；`r01`、`r02`（已作废）、`r03` 的 `/api/executions/detail` 元数据与 `/api/executions/plan` 返回的 `plan` 对象及 `plan_json` 字节流与 `reference_link.py` **逐字节一致（`0` 差异）**；
- **SQL 层**：`run_ident` 精确 `3` 行（`1:r01:EXECUTION`、`2:r02:EXECUTION`、`3:r03:EXECUTION`），`run_execution` 精确 `3` 行（`r01 PLANNED`、`r02 ENDED/VOIDED superseded_by=r03`、`r03 PLANNED`），`run_plan` 精确 `3` 行（字节长度分别为 `16964`、`25309`、`5932`，与参考实现规范序列化字节数完全相等）。

---

## 4. C 部分：阶段 3 复盘材料与结论

### 4.1 规范核查

1. **阶段 3 全链路未发现新的规范漏洞（无需修改规范文件）**
   - **材料**：步骤 `3.0` 试运行阶段上报的两项规范细化点（`五、8` 带括号的 `{本字段} 属于 {集合}` 填写方式判定、`五、7` 复合字段上自然语言字段校验在定位出处后进入下层前判定）已在进入正式推进前由用户拍板写入 v9.17（`DEC-20261216-02`）。此后经过 `3.0`（`158` 个用例、`1513` 个覆盖格 `0` 空格）、`3.1`–`3.4` Java/SQL/页面实现、A2 全量 `18` 个样例类型双算比对及 B 真实页面走查，`L1`–`L2`、`D1`–`D2`、`S4`/`S10`、`G2`–`G3`、`V2`/`V9` 等规则闭合自洽，无任何歧义或冲突。
   - **结论**：规范保持 `v9.17` 不变，无需升级规范版本，可直接进入阶段 4（运行底座）。

### 4.2 页面体验观察

1. **准备执行保存成功并进入详情后，点“返回执行列表”仍保留上方展开的长预览区**
   - **材料**：走查第 2、3 步在主视图预览长计划（如 `def/goal/goal@1`）并点击 `生成并保存执行计划` 自动进入详情页后，若点击左上角 `← 返回执行列表` 回到主视图，上方 `#exec-preview-result-box` 仍保持此前展开的长计划内容，将下方 `#exec-list-panel` 推到首屏之外，需再点一次 `清空预览` 才能在首屏直接看到执行记录列表（截图 `m3-10-exec-main-with-r01.png` vs `m3-11-cleared-preview-list.png`）。
   - **出处**：`web/executions.js`、走查截图 `m3-10-exec-main-with-r01.png`。
   - **结论**：不阻塞当前功能（顶栏有显式 `清空预览` 按钮）；留待步骤 `5.9`（执行查看页在同一 `#tab-executions` 页签演进时）顺带优化：准备执行成功落库切换至详情视图时自动收起或重置已完成落库的预览面板。

2. **执行记录列表窄列状态徽章与两字表头在长入口类型行内发生折行**
   - **材料**：走查第 4 步当执行列表中包含较长的入口类型按钮（如 `def/sample/param/portfolio@1 · 项目集`）时，同一表格右侧窄列中的短徽章 `已就绪`、`已保存` 折成了两行（`已就` / `绪`、`已保` / `存`），表头 `执行结局`、`结束时间` 也折为两行（截图 `m3-21-list-3-executions.png`）。
   - **出处**：`web/styles.css`、`web/executions.js`、走查截图 `m3-21-list-3-executions.png`。
   - **结论**：不影响信息可读性与交互；留待步骤 `5.9` 扩展 `#tab-executions` 列表与运行状态列时，统一为表格短状态徽章与窄列表头补充 `white-space: nowrap`。

### 4.3 安全隔离机制复评（承接阶段 2 复盘第 4.5 节第 2 条）

1. **“AI 使用对正式库只读的数据库账号”阶段 3 复评**
   - **材料**：`docs/milestones/stage-2.md` 第 4.5 节第 2 条约定在阶段 3 里程碑复评是否拆分数据库只读账号。回顾 `2.11` 与 `3.0`–`3.4` 全自动推进及本次里程碑验证：自动推进框架在每次步骤 `PREFLIGHT` 前自动生成 `00-prod-backup.sql`（`mysqldump --single-transaction`），在每次无头模型调用前后、全套验证前后及合入第 ③ 段前后均对正式库全部 `21` 张表执行 `COUNT(*) + CHECKSUM TABLE + flyway_schema_history` 机械校验，并强制检查 `SHOW DATABASES LIKE 'baton_check_%'` 为空与唯一 `8080` Java 进程守恒；全程实现正式库零误写、零漂移。与此同时，同机同系统用户下应用程序自身连接正式库的凭据对本地进程可读，拆分 MySQL 账号并不能构成越权隔离边界，反而增加维护双套本机数据库配置的复杂度。
   - **结论**：维持现状，不拆分本地 MySQL 只读账号；继续由自动推进框架的“步前只读 `mysqldump` 备份 + 每次调用前后全表 `COUNT(*) + CHECKSUM TABLE` 守恒校验 + `baton_check_%` 临时库清空核对 + `baton-demo-browser` 端口白名单”四道机械护栏保障正式库安全。

### 4.4 自动推进流程与阶段 4 预防经验

1. **审查者额度耗尽自动回退与双口径验证台核对运行稳定**
   - **材料**：阶段 3 推进初期落地的两项框架增强——① 审查者 `claude-opus-5-5-high` 命中第三方额度耗尽白名单且现场干净时自动归档 `.quota-primary.*` 并回退至 `gemini-4-carbon-high`（`REQ-20261217-002`）；② `MERGE_STAGE_3` 与 `--selftest` 采用“全仓 `casecheck` 总数 + Java 已注册用例总数”双口径推导核对（`DEC-20261217-01`）——支撑 `3.0`→`3.4` 全链路连续无人值守合入，`3.1`、`3.2`、`3.3`、`3.4` 四个代码实现步全部在 `round 0`（`0` 轮代码返工）一次通过全套验证与独立审查。
   - **结论**：保持现有主备模型自动回退与双口径合入核对机制不变。

2. **跨步骤建表边界与 `x.0` 前置 `state` 解耦经验（供阶段 4 `4.0`–`4.6` 遵循）**
   - **材料**：步骤 `3.1` 曾因 `3.0` 在 `TC-LINK-EXEC` 中提前预置了 `3.3` 才建表的 `plan` 字段而触发一次类别 2 上报（`DEC-20261217-02`）。阶段 4 包含 `4.1`（素材表）、`4.2`（实例与字段值表）、`4.3`（纯求值）、`4.4`（问题记录表）、`4.5`（AI 调用缓存与日志扩展）、`4.6`（出处定位）多个分步建表与纯函数步骤。
   - **结论**：阶段 4 的 `4.0` 用例设计步在设计各组 `TC-SRC*.json`、`TC-INST*.json`、`TC-EVAL*.json`、`TC-PROB*.json`、`TC-AI*.json` 的前置 `state` 契约时，必须严格对齐 `4.1`–`4.6` 各步各自的建表边界与“一个用例组只属于一步”原则（例如 `4.1` 素材登记用例组不依赖 `4.2` 的实例表，`4.2` 实例用例组不要求预置 `4.4` 才建表的问题记录详细表结构，且 `4.1` 与 `4.6` 拆分为各自独立的 `TC-SRC*.json` 用例组文件），从源头避免跨步表结构契约冲突。
