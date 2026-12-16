# 阶段 2（类型库）里程碑验证与复盘记录

- **基线提交**：`92138255ec5038b1a60f5f23281b13706c037a0bb09c048d090393d1e9581d25`（`feat(ui): 切换概念定义入口，旧概念模块只读 (plan step 2.10)`）
- **关联需求单**：`REQ-20261215-002`（阶段 2 里程碑验证与复盘）、`REQ-20261215-004`（第 8 步外部模型修改级联设计包）
- **验证日期**：`2026-12-15`
- **规范依据**：`docs/meta-logic-v9.15.md`、`docs/implementation-plan-v11.md`（第三节阶段 2 里程碑、第四节 2.1–2.10、第八节第 7 条）

---

## 1. 环境与隔离

### 1.1 临时构建、双临时实例与正式库零触碰护栏

1. **离线归档构建（不触碰主仓库构建产物）**：
   - 执行 `01-prepare.sh`，将 `9213825` 源码通过 `git archive` 解出至 `/tmp/baton-m2-check/src-9213825`，使用 `mvn -o package -DskipTests` 离线打包产出 `/tmp/baton-m2-check/src-9213825/server/target/baton-0.0.1-SNAPSHOT.jar`：
     `SHA-256 = 8a67b4f5a5a0567203c4b3ddd2c6bb00e92fed5beda364bbc80493ba1e757bdf`
   - 主仓库 `server/target/baton-0.0.1-SNAPSHOT.jar` 在准备阶段与清理阶段前后经 `stat` + `diff -u` 核对完全未变。

2. **两个临时库与两个独立实例**：
   - **核对实例（A2）**：端口 `18082`，显式绑定临时库 `baton_check_m2_auto`（首次启动 `PID 45584`，执行 `V1`–`V6` 共 `6` 条迁移；`16:01` 重启后 `PID 56992`，启动日志确认 `Current version of schema baton_check_m2_auto: 6`、`No migration necessary`）。
   - **演示实例（B）**：端口 `8081`，显式绑定临时库 `baton_check_m2_demo` 及专用静态资源目录 `/tmp/baton-m2-check/web-demo`（首次启动 `PID 45586`；`16:01` 重建临时库并重启后 `PID 56903`，启动日志确认 `Successfully applied 6 migrations to schema baton_check_m2_demo, now at version v6`）。

3. **正式库 `baton` 前后只读对账与正式服务恢复核对**：
   - 里程碑准备前基线（`prod_counts_before.tsv`）、`03-a2.sh` 执行后、`04-compare.sh` 比对时、`05-cleanup.sh` 清理后，以及 `./bin/restart.sh` 恢复 `8080` 正式服务（`PID 79704`）并运行验证台根节点 `1410` 个用例后，正式库 `baton` 的 13 张表行数五次核对逐行完全一致（`diff -u` 零差异），`flyway_schema_history` 最后一条始终为 `V6__type_library_builtin_seed.sql`（`installed_rank = 5, version = 6, success = 1`）：

| 表名 | 准备前基线 | A2 完成后 | `04-compare` 时 | `05-cleanup` 后 | `8080` 恢复并跑完 1410 用例后 |
|---|---:|---:|---:|---:|---:|
| `type_design` | 0 | 0 | 0 | 0 | 0 |
| `type_def` | 14 | 14 | 14 | 14 | 14 |
| `type_version` | 14 | 14 | 14 | 14 | 14 |
| `type_version_cause` | 0 | 0 | 0 | 0 | 0 |
| `type_param` | 0 | 0 | 0 | 0 | 0 |
| `type_field` | 34 | 34 | 34 | 34 | 34 |
| `type_field_arg` | 0 | 0 | 0 | 0 | 0 |
| `type_check` | 10 | 10 | 10 | 10 | 10 |
| `type_field_check` | 15 | 15 | 15 | 15 | 15 |
| `type_literal_ref` | 0 | 0 | 0 | 0 | 0 |
| `concept_definition` | 2 | 2 | 2 | 2 | 2 |
| `concept_version` | 2 | 2 | 2 | 2 | 2 |
| `concept_element` | 9 | 9 | 9 | 9 | 9 |

   - `05-cleanup.sh` 执行结果：已终止 `18082`（`PID 56992`）与 `8081`（`PID 56903`），删除 `baton_check_m2_auto` 与 `baton_check_m2_demo`，确认 `SHOW DATABASES LIKE 'baton_check_m2_%'` 输出为空；`/tmp/baton-m2-check` 目录及核对产物按约定保留。
   - `./bin/restart.sh` 恢复结果：`ps aux | grep baton-0.0.1-SNAPSHOT.jar | grep -v grep` 确认唯一服务进程 `PID 79704`（端口 `8080`）；`POST /api/workbench/run` 运行根节点 `root` 返回 `totalCases=1410, passedCases=1410, failedCases=0, failures=[]`（第 1 层词法 `323/323`、第 2 层句法 `238/238`、第 3 层定义与检查 `548/548`、第 4 层类型库 `301/301`）。

### 1.2 演示页面唯一差异证明（`web-demo.diff`）

`/tmp/baton-m2-check/web-demo` 相对 `9213825` 归档源码 `web/` 的递归 `diff -ruN`（保存在 `/tmp/baton-m2-check/state/web-demo.diff`）证明仅修改了顶栏副标题一行：

```diff
diff -ruN /tmp/baton-m2-check/src-9213825/web/index.html /tmp/baton-m2-check/web-demo/index.html
--- /tmp/baton-m2-check/src-9213825/web/index.html	2026-12-15 11:02:14
+++ /tmp/baton-m2-check/web-demo/index.html	2026-12-15 14:34:54
@@ -10,7 +10,7 @@
     <header class="topbar">
       <div class="topbar-brand">
         <h1>Baton 控制台</h1>
-        <p class="subtitle">需求固化追踪、概念定义拆解与 AI 模型调用管理（数据源：MySQL <code>baton</code> 库）</p>
+        <p class="subtitle">演示实例：临时库 baton_check_m2_demo（端口 8081）</p>
       </div>
       <nav class="tab-nav" role="tablist" aria-label="主功能模块">
         <button type="button" class="tab-btn active" data-tab="requirements">需求管理</button>
```

### 1.3 过程偏差记录

1. **进程随 Antigravity 重启终止与演示库重建**：
   `2026-12-15 15:15:19`，首次启动的三个进程——正式服务（`8080`, `PID 41120`）、核对实例（`18082`, `PID 45584`）与演示实例（`8081`, `PID 45586`）因 Antigravity 重启同时收到终止信号并正常关闭；演示库 `baton_check_m2_demo` 当时无人写入（仍处于仅含 14 个内置类型的初始状态），因此重建。其后改为：里程碑验证期间 `8080` 正式服务保持停止，相关护栏统一改为当次 `lsof` 确认 `8080` 无监听进程且正式库 13 张表行数与 `prod_counts_before.tsv` 一致；本会话交出脚本路径命令后，两个临时实例并非由用户在外部系统终端手工执行，而是由 Antigravity 在内置终端（工作目录 `/Users/miao/Work/me/baton`，提示符 `(base) ➜  baton git:(main)`）执行 `/tmp/baton-m2-check/scripts/06-restart-demo.sh`（`8081`, `PID 56903`）与 `/tmp/baton-m2-check/scripts/07-start-auto.sh`（`18082`, `PID 56992`，复用已完成 A2 的 `baton_check_m2_auto`、零新迁移）启动并将输出回贴至本会话（收尾阶段的 `05-cleanup.sh` 与 `./bin/restart.sh` 则由本会话直接执行）。
2. **原版比对在第 8 步之前已通过；为把第 8 步也纳入核对，追加了分段比对**：
   页面走查完成第 1–7 步后，于 `18:07:01`–`18:07:18`（早于第 8 步 `18:10:33` 复制 `ai-pack` 与 `18:15:01` 首次确认导入）运行原版 `/tmp/baton-m2-check/scripts/04-compare.sh`，HTTP 接口层（`32` 个类型、`21` 个定稿版本、`4` 个设计含进行中级联设计的 `2` 份草稿）与 SQL 10 张 `type_*` 表全量逐行严格比对均以 0 差异通过（服务端访问日志见 `/tmp/baton-m2-check/auto/logs/baton.log` L23–L46 `18:07:17.553`–`18:07:17.747` 与 `/tmp/baton-m2-check/demo/logs/baton.log` L104–L127 `18:07:17.751`–`18:07:17.843`）。随后用户在清理前接着在演示实例上完成了第 8 步（外部模型修改级联草稿导入并定稿 `级联：人员补充参数`）；为把第 8 步也纳入核对，追加了分段比对——将 `/tmp/baton-m2-check/scripts/04-compare.sh` 改写为三段式比对（第 1–7 步重叠范围双库严格比对 + 级联设计精确两处传参差异与 V2 锁定核对 + 第 8 步新增 5 个版本与 4 个设计状态对照 `reference_library.py` 严格比对）加正式库护栏；原版脚本备份为 `/tmp/baton-m2-check/state/04-compare.sh.orig`，改动 `diff -u` 保存在 `/tmp/baton-m2-check/state/04-compare.sh.diff`。

---

## 2. A 部分：机械核对

### 2.1 A1 计划对账（步骤 2.1–2.10）

| 步骤 | 计划验收要求 | 合入提交（关联需求单） | 对应测试类 / 用例组 / 核对脚本 | 实测数字与出处（均标明“合入时”或“当前 main 上”口径） |
|---|---|---|---|---|
| `2.1` 类型库的表 | 迁移在 MySQL 与 H2 上都能跑；旧表不动；种子数据读出后与 `builtin.json` 一致 | `6f68f62`（`REQ-20261211-020`、`REQ-20261212-001`） | `TypeLibraryMigrationTest`、`TypeLibraryRowMapperTest`、`docs/design/db/tools/roundtrip.py` | `TypeLibraryMigrationTest`：合入时 `4/4` 通过、当前 `main` 上 `6/6` 通过（2.2 增补 2 项；断言 `V5` 与 `type-library.sql`、`V6` 与生成器输出逐字节一致，读出与 `builtin.json` 一致）；`TypeLibraryRowMapperTest`：合入时与当前 `main` 上均为 `3/3` 通过；合入时正式库执行 `V5`、`V6` 迁移后旧表行数不变 |
| `2.2` 存取（数据库版类型目录） | `TC-DB` 全部通过：全部样例和全部内置类型存入再读出，与原定义完全一致 | `c18b501`、`4cb7a6a`（`REQ-20261212-002`～`004`） | `TC-DB.json`、`JdbcTypeCatalogUnitTest`、`JdbcTypeCatalogCorpusRoundtripTest`、`MySqlTypeCatalogTest`、`db_corpus_manifest.py` | `TC-DB`：合入时 `63/63` 通过、当前 `main` 上 `79/79` 通过（`prep-2.6` 增补 16 例列宽超长）；`JdbcTypeCatalogUnitTest`：合入时与当前 `main` 上均为 `5/5` 通过；`JdbcTypeCatalogCorpusRoundtripTest`：合入时与当前 `main` 上均为 `1/1` 通过（核对语料在合入时与当前 `main` 上均为 `397` 份：`OK=357`、`REFERENCE_UNRESOLVED=13`、`STORAGE_CONFLICT=27`，其中 `OK` 含带 `finalized` 的 `26` 份） |
| `prep-2.3` 用例拆组 | `TC-VER` 按实现步骤机械拆为 `TC-V-DRAFT`、`TC-V-FINAL`、`TC-V-CASCADE`，计划升为 `v11` | `fd03495`、`fe39418`（`REQ-20261212-005`、`REQ-20261213-001`） | `docs/tests/tc-ver-split.tsv`、`casecheck.py` | 合入时将 `TC-VER` `147` 例拆为 `TC-V-DRAFT` `64` 例、`TC-V-FINAL` `56` 例、`TC-V-CASCADE` `27` 例（当前 `main` 上分别为 `72`、`58`、`30` 例）；合入时与当前 `main` 上 `casecheck.py --reference` 覆盖矩阵均 `0` 空格通过 |
| `2.3` 设计与草稿 | `TC-V-DRAFT` 全部通过 | `99e99d6`、`4c81462`（`REQ-20261213-002`） | `TC-V-DRAFT.json`、`LibraryOperationsTest`、`MySqlTypeCatalogTest` | `TC-V-DRAFT`：合入时 `67/67` 通过（增补 3 例后向/自指引用字段草稿保存、删除、放弃）、当前 `main` 上 `72/72` 通过（`prep-2.6` 增补 5 例列宽超长）；`LibraryOperationsTest`：合入时 `25/25` 通过、当前 `main` 上 `27/27` 通过 |
| `2.4` 定稿 | `TC-V-FINAL` 全部通过 | `d278e88`（`REQ-20261213-003`） | `TC-V-FINAL.json`、`VersionLockerTest`、`LibraryOperationsTest` | `TC-V-FINAL`：合入时 `56/56` 通过、当前 `main` 上 `58/58` 通过（`prep-2.6` 增补 2 例 V2 锁定超长）；`VersionLockerTest`：合入时 `5/5` 通过、当前 `main` 上 `6/6` 通过 |
| `2.5` 一律级联升级与预演 | `TC-V-CASCADE` 全部通过 | `ea061d4`（`REQ-20261213-004`） | `TC-V-CASCADE.json`、`LibraryReplayTest`、`library_fuzz.py` | `TC-V-CASCADE`：合入时 `27/27` 通过、当前 `main` 上 `30/30` 通过（`prep-2.6` 增补 3 例级联超长）；`LibraryOperationsTest`：合入时 `25/25` 通过、当前 `main` 上 `27/27` 通过 |
| `prep-2.6` 存取四处收尾 | 列宽超长归入 `STORAGE_CONFLICT`、MySQL 严格模式启动核对、并发唯一键兜底、回滚异常安全、级联失败回放 | `dcc8198`（`REQ-20261213-006`、`REQ-20261214-001`） | `MySqlStrictModeCheckerTest`、`JdbcTransactionsTest`、`library-ops-replay.jsonl`、`library-ops-replay-cascade-failed.jsonl` | 合入时与当前 `main` 上均为：`MySqlStrictModeCheckerTest` `4/4` 通过、`JdbcTransactionsTest` `6/6` 通过、`library-ops-replay.jsonl` `1204` 条与 `library-ops-replay-cascade-failed.jsonl` `534` 条回放全部通过 |
| `2.6` 类型库接口 | 接口测试 | `e1a04a9`、`f3d9936`（`REQ-20261214-002`～`004`） | `TypeLibraryControllerCaseTest`、`TypeLibraryConcurrencyTest`、`TypeLibraryRequestParserTest` | `TypeLibraryControllerCaseTest`：合入时 `17/17` 通过（7 个测试方法含参数化展开）、当前 `main` 上 `39/39` 通过（25 个测试方法含参数化展开）；`TypeLibraryConcurrencyTest`：合入时与当前 `main` 上均为 `2/2` 通过；`TypeLibraryRequestParserTest`：合入时与当前 `main` 上均为 `1/1` 通过 |
| `prep-2.7` & `2.7` 导入导出与 `ai-pack` | `TC-V-IO` 全部通过；导出再导入，内容不变 | `c509a55`、`57393e9`（`REQ-20261214-005`～`007`） | `TC-V-IO.json`、`RawJsonValuesTest`、`DesignLibraryIoTest`、`library-io-replay.jsonl`、`ai_instructions.py` | 合入时与当前 `main` 上均为：`TC-V-IO` `62/62` 通过、`RawJsonValuesTest` `5/5` 通过、`DesignLibraryIoTest` `3/3` 通过、`library-io-replay.jsonl` `341` 条回放通过（当前 `main` 上 `LibraryReplayTest` `3/3` 共回放 `2079` 条）、`ai_instructions.py --check` 说明文字与 `5` 段源摘录逐字一致；`TypeLibraryControllerCaseTest` 合入时增至 `22/22` 通过（当前 `main` 上 `39/39` 通过） |
| `2.8` 只读页面 | `./bin/check.sh` 通过 | `ff6470e`（`REQ-20261214-008`、`REQ-20261214-009`） | `TypeLibraryReadCrossVerifier`、`ConsoleSmokeTest`、`docs/design/type-library-pages.md`（`G1`–`G5`、`B1`–`B9`） | `TypeLibraryControllerCaseTest` 合入时 `26/26` 通过（当前 `main` 上 `39/39` 通过）；`ConsoleSmokeTest` 合入时 `6/6` 通过（当前 `main` 上 `9/9` 通过）；合入时与当前 `main` 上 `./bin/check.sh` 均全部通过 |
| `2.9a` 设计与草稿编辑页面 | `./bin/check.sh` 通过 | `a466413`（`REQ-20261214-010`、`REQ-20261214-012`） | `ConsoleSmokeTest`、`TypeLibraryControllerCaseTest`、`docs/design/type-library-pages.md`（`G6`–`G7`、`B10`–`B15`） | `TypeLibraryControllerCaseTest` 合入时 `32/32` 通过（当前 `main` 上 `39/39` 通过）；`ConsoleSmokeTest` 合入时 `8/8` 通过（当前 `main` 上 `9/9` 通过）；合入时与当前 `main` 上 `./bin/check.sh` 均全部通过 |
| `2.9b` 定稿、`ai-pack` 与导入界面、不再推荐 | `./bin/check.sh` 通过 | `e0b6f21`、`932201c`（`REQ-20261214-011`） | `StaticCheckerUnitTest`、`TypeLibraryControllerCaseTest`、`ConsoleSmokeTest`、`docs/design/type-library-pages.md`（`G8`–`G10`、`B16`–`B20`） | 合入时与当前 `main` 上均为：`StaticCheckerUnitTest` `5/5` 通过、`TypeLibraryControllerCaseTest` `39/39` 通过、`ConsoleSmokeTest` `9/9` 通过、`./bin/check.sh` 全部通过 |
| `2.10` 切换入口与旧模块只读 | 冒烟测试通过 | `9213825`（`REQ-20261215-001`） | `ConsoleSmokeTest`、`ConceptControllerTests`、`ConceptIoControllerTest`、`docs/design/type-library-pages.md`（`G11`、`B21`–`B22`） | 当前 `main`（即 `2.10` 合入提交 `9213825`，`src-9213825` 实测）上：`./bin/check.sh` 中后端常规 `mvn test` `1634` 项通过（含 `LangCaseTest` `1410`、`ConceptControllerTests` `7`、`ConceptIoControllerTest` `3`）、页面冒烟 `ConsoleSmokeTest` `9` 项通过（Surefire 合计 `1643` 项，`0` 失败）；`casecheck.py --reference` `15` 个用例组 `1410` 个用例、覆盖矩阵格子 `1395` 个、样例解析点 `86` 处全部通过 |

### 2.2 A2 存入再读出实测结果（`18082` / `baton_check_m2_auto`）

执行 `/tmp/baton-m2-check/scripts/03-a2.sh`，经页面使用的同一组 `/api/type-library/*` HTTP 接口依次执行第 1–7 步操作序列，实测输出（`/tmp/baton-m2-check/state/03-a2-report.txt`）：

```text
STEP 1 OK: GET /api/type-library/types -> 14 builtin types, 0 static types
STEP 2 OK: imported samples.json -> design='语言样例集·构件样例' (12 drafts)
STEP 3 OK: finalized '语言样例集·构件样例' -> 12 versions, dynamic_fields=5
STEP 4 OK: imported & finalized '语言样例集·目标拆解' -> 6 versions, dynamic_fields=2
STEP 5 OK: finalized '人员补充参数' -> person@2, cascade items=7 (2 检查不通过, 2 已升级[task@2, milestone@2], 3 等待), cascade_design='级联：人员补充参数'
STEP 6 OK: verified '级联：人员补充参数' -> 2 cascade drafts, 2 S7 errors
STEP 7 OK: deprecated def/sample/basic/person@1 (verified 2 @1 finalized dependents, 2 @2 finalized dependents, 2 open cascade draft dependents)
A2 FINALIZED STRICT MATCH: all 21 finalized versions across 18 static types strictly equal reference_library.py (0 differences)
A2 DESIGNS STRICT MATCH: all 4 designs (3 已定稿 + 1 进行中级联设计含 2 草稿及 cascade_causes) strictly equal reference_library.py (0 differences)
A2 BUILTIN STRICT MATCH: all 14 builtin types (7 值类型 + 7 复合类型) strictly equal builtin.json (0 differences)
PROD_DB_UNTOUCHED_AFTER_A2=true
=== [03-a2] ALL A2 CHECKS PASSED ===
```

---

## 3. B 部分：页面走查、外部模型往返与分段比对

### 3.1 第 1–7 步浏览器页面走查

通过专用 MCP 服务器 `baton-demo-browser`（固定视口 `1440×900`，拦截 `127.0.0.1:8081` 以外的一切地址，如访问 `http://127.0.0.1:18082/` 直接被拦截拒绝），完全基于屏幕截图视觉定位操作 `http://127.0.0.1:8081/#concepts` 完成第 1–7 步：

- **第 1 步（只读）**：确认顶栏副标题为 `演示实例：临时库 baton_check_m2_demo（端口 8081）`，顶栏 5 个页签依次为 `需求管理`、`概念定义`、`AI模型`、`验证台`、`旧概念（只读）`，“类型浏览”总表显示 `显示 14 / 14 个类型`，表格共 14 行且“类别”列全为 `内置`（“最新版本”“草稿”“落后状态”三列全为 `-`，前 7 行与后 7 行全名及名称逐一一致）。
- **第 2–3 步（导入并定稿 `samples.json`）**：新建并导入 `语言样例集·构件样例`（12 项 `新增`），预演核对 `静态检查：通过（共 12 个概念可定稿）`、12 张卡片均为 `将成为 @1`、5 条 `运行时核验` 动态结构，确认定稿后 `def/sample/*@1` 共 12 个版本生成、无受影响上层类型。
- **第 4 步（导入并定稿 `goal.json`）**：导入并预演定稿 `语言样例集·目标拆解`（6 个概念可定稿、2 条动态结构），确认定稿后生成 `def/goal/*@1` 共 6 个版本。
- **第 5 步（编辑 `person` 底稿并定稿触发多层自动升级与级联设计）**：新建设计 `人员补充参数`，以 `def/sample/basic/person@1` 建立底稿（提示 `已以最新定稿版本建立底稿，并经服务端读回逐字核对一致。`），新增可选文本参数 `default_region`（`默认地区`）与第 2 条自然语言类型校验 `{$default_region} 有值时，口径按该地区习惯核对`，核验逐行差异（0 删除行、新增 `params` 8 行与第 2 条 `type_checks` 5 行、新规范文本共 119 行，`静态检查：通过`）并保存草稿（提示 `已保存并经服务端读回逐字核对一致。`）；预演并确认定稿生成 `def/sample/basic/person@2`，定稿完成报告“级联记录”依次列出 2 条 `检查不通过`（`event`、`team` 各报 `[S7]` 缺传 `$default_region`）、2 条 `已升级`（`task@2`、`milestone@2`）、3 条 `等待`（`project`、`appraisal`、`portfolio`）及级联设计 `级联：人员补充参数`。
- **第 6 步（只读查看级联设计）**：进入 `级联：人员补充参数`（`进行中`、`级联设计`、`草稿数：2`），确认 `事件`、`团队` 均带 `级联草稿` 徽章与原因 `def/sample/basic/person@2`，对应字段类型已改为 `def/sample/basic/person@2`；预演弹窗显示 `静态检查：有 2 处问题，当前不能定稿`、`确认定稿` 按钮禁用。
- **第 7 步（标为不再推荐）**：回到“类型浏览”（`显示 32 / 32 个类型`），进入 `def/sample/basic/person` 详情切换查看 `已定稿 @1`，核对确认弹窗列出 2 项引用 `@1` 的上层最新版本（`event@1`、`team@1`）、附注 `另有 2 个已定稿上层类型的最新版本引用该类型的其他版本。` 以及 2 项进行中草稿（`event`、`team`，所在设计 `级联：人员补充参数`）；点击 `确认标为不再推荐` 后顶栏与底部版本历史表 `@1` 行均标为 `不再推荐`，按钮消失。
- **核对结论**：第 1–7 步全部核对项与预期一致（**0 项不一致**）；走查中记录的页面使用体验问题统一归入第 4.3 节。

### 3.2 第 8 步外部模型往返与演示实例日志核查

1. **操作过程**：
   用户在 `8081` 演示实例上复制 `级联：人员补充参数` 的 `ai-pack`（`18:10:33.624 GET /api/type-library/designs/ai-pack`），交给外部模型（Opus 5.5，对应 `REQ-20261215-004`）要求为 `def/sample/dyn/event#witnesses` 与 `def/sample/list/team#members` 补上传参 `default_region = "中国"`；将模型输出导入确认后，于 `18:22:03` 预演通过、`18:22:24` 确认定稿 `级联：人员补充参数`。

2. **演示实例日志（`/tmp/baton-m2-check/demo/logs/baton.log`）逐条核查**：
   `ApiRequestLoggingFilter` 调用 `LogPayloadSanitizer`（`DEFAULT_MAX_BODY_CHARS = 1024`），在日志中落盘紧凑 JSON 序列化后的 `reqBody` 前 `1024` 个字符及完整 `reqBody` 字符总长度（1024 字符之后的原文未写入日志）。`18:14` 前后全部 `/designs/import/preview` 与 `/designs/import` 请求共 5 条（对应日志第 156、157、158、165、166 行），无任何失败或报错请求：

| 日志行号与时间 | 请求与 `reqId` | 日志记录的 `reqBody` 总字符数与落盘 1024 字符前缀 `sha256` | 返回状态码、`valid`、错误数与摘要 |
|---|---|---|---|
| L156 `18:14:21.295` | `POST /api/type-library/designs/import/preview`（`req=68093a29e0e0`） | `total 4479 chars`<br>前缀 `sha256 = 0554652dcb911819e0bc523a1a2740bd4322c87d6a9099c1f82d86e1cb038e7d` | `200`；`valid: true`，错误 `0` 条；`design_action: "替换"`, `description_action: "不变"`, `event: "修改"`, `team: "修改"` |
| L157 `18:14:30.853` | `POST /api/type-library/designs/import/preview`（`req=2958fbd08bd1`） | `total 4479 chars`<br>前缀 `sha256 = 0554652dcb911819e0bc523a1a2740bd4322c87d6a9099c1f82d86e1cb038e7d` | `200`；`valid: true`，错误 `0` 条；`event: "修改"`, `team: "修改"` |
| L158 `18:15:01.421` | `POST /api/type-library/designs/import`（`req=60f4ad473f1c`） | `total 4686 chars`（`4479` + `,"preview":` 11 字符 + 196 字符 `preview`）<br>前缀 `sha256 = 0554652dcb911819e0bc523a1a2740bd4322c87d6a9099c1f82d86e1cb038e7d` | `200`；`valid: true`；`event: "修改"`, `team: "修改"`（**已正式提交入库**） |
| L165 `18:16:43.817` | `POST /api/type-library/designs/import/preview`（`req=cd996bf89613`） | `total 4479 chars`<br>前缀 `sha256 = 0554652dcb911819e0bc523a1a2740bd4322c87d6a9099c1f82d86e1cb038e7d` | `200`；`valid: true`，错误 `0` 条；`event: "不变"`, `team: "不变"` |
| L166 `18:16:50.251` | `POST /api/type-library/designs/import`（`req=6e28a5569bc0`） | `total 4686 chars`<br>前缀 `sha256 = 0554652dcb911819e0bc523a1a2740bd4322c87d6a9099c1f82d86e1cb038e7d` | `200`；`valid: true`；`event: "不变"`, `team: "不变"` |

   - **两次提交文本是否相同**：全部 3 次预览与 2 次确认导入的 `1024` 字符落盘前缀 `sha256` 完全相同（`0554652dcb911819e0bc523a1a2740bd4322c87d6a9099c1f82d86e1cb038e7d`），3 次预览序列化总长度完全相同（均为 `4479` 字符），2 次确认导入序列化总长度完全相同（均为 `4686` 字符），且第二次预览/确认导入相对于第一次已落库的草稿返回 `event: "不变"`、`team: "不变"`、`description_action: "不变"`；对照落库后的规范设计包反推，无尾换行符的 2 空格缩进规范 JSON 正文长度恰为 `3927` 字符（Jackson 紧凑序列化 `{"text":...}` 恰为 `4479` 字符，推导正文全文 `sha256 = 53f7911d7fb8aa34f06113dd138c9fda553fdbd06dbcec5115fd9b9160c3eb58`），两次提交文本一致。
   - **是否提示了“已从回复中提取 JSON 代码块”**：该提示由前端 `runImportPreview()`（`web/type-library-designs.js:1982-2020`）在发请求前本地解析并写入 `#tl-import-extract-notice`，不随请求发送给服务端，因此服务端日志不直接记录该提示是否展示（另由 `total 4479 chars` 对应末尾无换行符的 `3927` 字符纯 JSON 正文看，若经 `/```json[ \t]*\r?\n([\s\S]*?)```/g` 提取会保留代码块闭合围栏前的尾换行使 `reqBody` 总长为 `4481` 字符，故实际提交更符合直接复制纯 JSON 正文）。
   - **核查结论**：**外部模型的第一次输出在首次预览（`18:14:21.295`）时即一次性通过（`valid: true`，错误条数 `0`），问题清单完全没有来回过（0 次返工）**；第二次导入只是因为第一次“确认导入”（`18:15:01.421`）成功后页面无明确完成提示，导致重复操作了一次。

3. **第 8 步定稿与多层自动级联结果**：
   `18:22:24` 定稿 `级联：人员补充参数` 后，`def/sample/dyn/event@2` 与 `def/sample/list/team@2` 定稿（均保留 `upgrade_reason = "级联"`、原因 `["def/sample/basic/person@2"]`），此前处于“等待”的 3 个上层类型全部自动级联升级至 `@2`：`def/sample/param/project@2`（原因 `team@2`、`milestone@2`）、`def/sample/chain/appraisal@2`（原因 `project@2`）、`def/sample/param/portfolio@2`（原因 `project@2`）；全库 4 个设计全部为 `已定稿`，32 个类型 `has_draft` 全为 `false`、`outdated` 全为 `false`。

### 3.3 分段比对实测结果（`04-compare.sh`）

执行修改后的 `/tmp/baton-m2-check/scripts/04-compare.sh`（改动 diff 见 `/tmp/baton-m2-check/state/04-compare.sh.diff`，报告见 `/tmp/baton-m2-check/state/04-compare-report.txt`），四项核对全部通过：

1. **护栏**：`8080` 端口无进程监听，正式库 `baton` 13 张表行数与 `prod_counts_before.tsv` 完全一致。
2. **第 1 段（第 1–7 步重叠范围双库严格比对，只忽略自增 `id` 和时间戳）**：
   - 第 1–5 步产生的 21 个定稿版本在 HTTP `/versions`（仅忽略 `finalized_at`）与 SQL 9 张定义/版本表（按自然键 `JOIN`，仅忽略代理 `id` 与时间戳时刻）中双库 0 差异；
   - 前 3 个设计（`语言样例集·构件样例`、`语言样例集·目标拆解`、`人员补充参数`）的名称、说明、状态在 HTTP 与 SQL `type_design` 中双库 0 差异；
   - 两库 HTTP 与 SQL 均确认唯独 `def/sample/basic/person@1` 的“不再推荐”为是，其余全部版本均为否。
3. **第 2 段（级联设计“级联：人员补充参数”比对与 V2 锁定说明）**：
   - 名称（`级联：人员补充参数`）与级联原因（`event`、`team` 均为 `["def/sample/basic/person@2"]`）在两库 HTTP 与 SQL `type_version_cause` 中完全一致；
   - 演示库 `def/sample/dyn/event@2`、`def/sample/list/team@2` 的定义与核对库对应的两份级联草稿相比，差异**恰好且仅有**两条传参：`event#witnesses` 与 `team#members` 各增加 `{"param": "default_region", "value": "\"中国\""}`（除此之外 HTTP 规范定义与 SQL `type_field_arg` 均 0 其他差异）；
   - **V2 锁定补上的版本号说明**：经 `reference_library.py` 的 `_static_deps_of_entry` 扫描两份定义全部 V2 静态类型引用槽位，`event` 与 `team` 中唯一的静态类型引用均为 `def/sample/basic/person@2`（在第 5 步级联 3.4 生成级联草稿时已带 `@2`），其余均为内置类型、动态类型路径或同类型字段引用，表达式中无静态类型字面量——**第 8 步定稿时 V2 新补上的版本号为 `0` 处**。
4. **第 3 段（第 8 步结果与参考实现 `reference_library.py` 严格比对）**：
   - 在 `reference_library.py` 中接着第 7 步为两份级联草稿加上上述两条传参保存并定稿 `级联：人员补充参数`，演示库中第 8 步新产生的 5 个版本（`event@2`、`team@2`、`project@2`、`appraisal@2`、`portfolio@2`，含完整定义、升级原因、级联原因、`deprecated`）及全部 4 个设计的状态（均为 `已定稿`）与参考实现逐项严格一致（0 差异；演示库全部 26 个定稿版本整体亦与参考实现 0 差异）。

`04-compare.sh` 原始输出：

```text
=== [04-compare] 护栏检查：8080 无监听进程且正式库 baton 13 张表行数与基线一致 ===
PROD_UNTOUCHED_OK: port_8080=empty, prod_13_tables=matched
=== [04-compare] 第 1 段：第 1–7 步重叠范围双库严格比对 (仅忽略自增 id 与时间戳) ===
1.1 HTTP 21 FINALIZED VERSIONS MATCH: def/goal/effect@1, def/goal/goal@1, def/goal/indicator@1, def/goal/resource@1, def/goal/restriction@1, def/goal/scenario_effect@1, def/sample/basic/person@1, def/sample/basic/person@2, def/sample/chain/appraisal@1, def/sample/dyn/event@1, def/sample/dyn/metric@1, def/sample/dyn/review@1, def/sample/list/team@1, def/sample/param/milestone@1, def/sample/param/milestone@2, def/sample/param/portfolio@1, def/sample/param/project@1, def/sample/param/task@1, def/sample/param/task@2, def/sample/recursion/outline@1, def/sample/time/schedule@1
1.1 SQL MATCH: type_def -> rows=32 (0 differences)
1.1 SQL MATCH: type_version(14 builtin + 21 finalized) -> rows=35 (0 differences)
1.1 SQL MATCH: type_version_cause(21 finalized) -> rows=3 (0 differences)
1.1 SQL MATCH: type_param(14 builtin + 21 finalized) -> rows=19 (0 differences)
1.1 SQL MATCH: type_field(14 builtin + 21 finalized) -> rows=125 (0 differences)
1.1 SQL MATCH: type_field_arg(21 finalized) -> rows=16 (0 differences)
1.1 SQL MATCH: type_check(14 builtin + 21 finalized) -> rows=27 (0 differences)
1.1 SQL MATCH: type_field_check(14 builtin + 21 finalized) -> rows=55 (0 differences)
1.1 SQL MATCH: type_literal_ref(14 builtin + 21 finalized) -> rows=1 (0 differences)
1.2 FIRST 3 DESIGNS MATCH (HTTP & SQL): ['语言样例集·构件样例', '语言样例集·目标拆解', '人员补充参数'] -> status=已定稿/FINALIZED, name & description identical (0 differences)
1.3 DEPRECATED FLAG MATCH (HTTP & SQL): def/sample/basic/person@1 deprecated=true; all other versions (auto 20 finalized / demo 25 finalized + 14 builtin) deprecated=false
=== [04-compare] 第 2 段：级联设计“级联：人员补充参数”名称、级联原因、定义差异与 V2 锁定核对 ===
2.1 CASCADE DESIGN NAME & CAUSES MATCH (HTTP & SQL): name='级联：人员补充参数', cascade_causes={"def/sample/dyn/event": ["def/sample/basic/person@2"], "def/sample/list/team": ["def/sample/basic/person@2"]}
2.2 V2 LOCK CHECK [def/sample/dyn/event]: draft_static_refs=[('def/sample/basic/person', 2)], final_static_refs=[('def/sample/basic/person', 2)], newly_added_version_suffixes=0 (唯一静态类型引用 def/sample/basic/person@2 在第 5 步生成级联草稿时已带 @2)
2.2 UNIFIED DIFF [def/sample/dyn/event draft vs @2]:
    --- auto_draft:def/sample/dyn/event
    +++ demo_v2:def/sample/dyn/event@2
    @@ -17,7 +17,13 @@
           "list_spec": {
             "min_items": 1
           },
    -      "type": "def/sample/basic/person@2"
    +      "type": "def/sample/basic/person@2",
    +      "arguments": [
    +        {
    +          "param": "default_region",
    +          "value": "\"中国\""
    +        }
    +      ]
         },
         {
           "identifier": "detail_structure",
2.2 EXACT DIFF VERIFIED [def/sample/dyn/event]: auto draft + witnesses.arguments=[{"param": "default_region", "value": "\"中国\""}] == demo def/sample/dyn/event@2 (0 other differences)
2.2 V2 LOCK CHECK [def/sample/list/team]: draft_static_refs=[('def/sample/basic/person', 2)], final_static_refs=[('def/sample/basic/person', 2)], newly_added_version_suffixes=0 (唯一静态类型引用 def/sample/basic/person@2 在第 5 步生成级联草稿时已带 @2)
2.2 UNIFIED DIFF [def/sample/list/team draft vs @2]:
    --- auto_draft:def/sample/list/team
    +++ demo_v2:def/sample/list/team@2
    @@ -18,6 +18,12 @@
             "min_items": 1
           },
           "type": "def/sample/basic/person@2",
    +      "arguments": [
    +        {
    +          "param": "default_region",
    +          "value": "\"中国\""
    +        }
    +      ],
           "field_checks": [
             {
               "scope": "整体",
2.2 EXACT DIFF VERIFIED [def/sample/list/team]: auto draft + members.arguments=[{"param": "default_region", "value": "\"中国\""}] == demo def/sample/list/team@2 (0 other differences)
2.2 SQL type_field_arg DIFF MATCH: exact 2 added rows (event.witnesses & team.members default_region='"中国"', 0 removed/changed existing rows)
=== [04-compare] 第 3 段：第 8 步结果与参考实现 reference_library.py 逐项严格比对 ===
3.1 STEP-8 VERSION STRICT MATCH [def/sample/dyn/event@2]: upgrade_reason=级联, causes=["def/sample/basic/person@2"], deprecated=False (definition & metadata strictly equal reference_library.py)
3.1 STEP-8 VERSION STRICT MATCH [def/sample/list/team@2]: upgrade_reason=级联, causes=["def/sample/basic/person@2"], deprecated=False (definition & metadata strictly equal reference_library.py)
3.1 STEP-8 VERSION STRICT MATCH [def/sample/param/project@2]: upgrade_reason=级联, causes=["def/sample/list/team@2", "def/sample/param/milestone@2"], deprecated=False (definition & metadata strictly equal reference_library.py)
3.1 STEP-8 VERSION STRICT MATCH [def/sample/chain/appraisal@2]: upgrade_reason=级联, causes=["def/sample/param/project@2"], deprecated=False (definition & metadata strictly equal reference_library.py)
3.1 STEP-8 VERSION STRICT MATCH [def/sample/param/portfolio@2]: upgrade_reason=级联, causes=["def/sample/param/project@2"], deprecated=False (definition & metadata strictly equal reference_library.py)
3.1 ALL 26 FINALIZED VERSIONS IN DEMO STRICTLY EQUAL reference_library.py (0 differences)
3.2 ALL 4 DESIGNS STRICT MATCH reference_library.py: 语言样例集·构件样例(已定稿), 语言样例集·目标拆解(已定稿), 人员补充参数(已定稿), 级联：人员补充参数(已定稿) (0 differences)
=== [04-compare] ALL SEGMENTED COMPARISONS & GUARDRAILS PASSED WITH ZERO UNEXPECTED DIFFERENCES ===
```

---

## 4. C 部分：复盘材料与结论

结论于 2026-12-16 定下：标明“用户决定”的，由用户逐项拍板；其余为外部审查给出的默认结论，经用户过目、未提异议。

### 4.1 规范

1. **V3 中以“并且”开头那句的措辞**
   - **材料**：`docs/meta-logic-v9.15.md` 在 v9.15 往 V3 中间补入“落后状态”的说明句后，紧随其后的 `“并且整棵依赖树满足 V6。”` 独立成句，与前一句的主语和句式衔接不顺。原文为：`“这条只约束草稿中写出的类型名；已定稿版本中 V2 记下的版本号可以低于最新（落后状态），沿依赖树往下解析和检查时，按记下的版本号取。并且整棵依赖树满足 V6。任何一份草稿不通过，整个设计都不定稿，状态不变”`。
   - **出处**：`docs/meta-logic-v9.15.md:860`、`REQ-20261215-002`。
   - **结论**：按外部审查建议修改措辞：V3 中“并且整棵依赖树满足 V6。”改为“此外，定稿时整棵依赖树必须满足 V6。”，不改含义；规范升为 v9.16（2026-12-16 用户决定）。

2. **S7 要求可选参数也必须传参**
   - **材料**：规范 S7 规定 `“使用带依据参数的复合类型时，每个依据参数都必须传值，并且只传一次；传入值的类型要和参数类型一致，数量要相容……可选参数除此之外，还可以接收可选字段、可选参数”`，即参数声明为“可选”仅放宽传入值的数量相容范围（允许传可能为空的可选字段或可选参数），并不允许调用方省略该参数的传参条目。本次演示第 5 步为 `def/sample/basic/person@2` 新增**可选**参数 `$default_region` 后，直接引用 `person` 且未写 `$default_region` 传参的两个上层类型 `def/sample/dyn/event`（`#witnesses`）与 `def/sample/list/team`（`#members`）在级联静态检查中均因 `[S7] .../传参$default_region` 检查不通过而停在级联设计 `级联：人员补充参数` 中，须显式补上传参后才能定稿。
   - **出处**：`docs/meta-logic-v9.15.md:429`、`server/src/test/resources/lang/TC-S-ARG.json`、本次里程碑演示第 5–6 步与第 8 步实测。
   - **结论**：维持现状：可选参数也必须传参，以后需要时再调整（2026-12-16 用户决定）。

### 4.2 存储与级联边界

1. **级联设计名超出 128 字列宽**
   - **材料**：有级联草稿需要落入级联设计时，系统按规则拼出设计名 `"级联：<触发的设计名称>"`（每嵌套一层再多 3 个字符）。`type_design.name` 列宽为 `VARCHAR(128)`；当触发设计名超过 125 个字符且出现至少一项级联“检查不通过”时，定稿（及预演）在写库阶段报 `STORAGE_CONFLICT` 并整单回滚。
   - **出处**：`docs/meta-logic-v9.15.md:878`、`docs/design/db/type-library.sql:16`、`docs/tests/README.md:263`、`docs/design/type-library-pages.md:60`、`TC-V-CASCADE-029`、`TC-V-CASCADE-030`、`REQ-20261213-006`、`REQ-20261215-002`。
   - **结论**：维持现状：预演与定稿走同一条写库路径，定稿前就能发现；出错时整单回滚，不会写坏库；不改规范与库表。

2. **定稿时 V2 锁定或级联升版导致的列宽超长**
   - **材料**：草稿保存与静态检查时未超列宽，但在定稿阶段 V2 锁定为不带版本引用补上 `@版本号`、或级联 3.4 将旧版本号替换为位数更多的新版本号（如 `@9` → `@10`）后，可能令校验原文超过 `VARCHAR(2000)` 或类型字面量超过 `VARCHAR(255)`，表现为“单草稿静态检查通过，但定稿/预演报 `STORAGE_CONFLICT` 整体回滚”（只读页与预演弹窗目前已为此固定加注 `“不含定稿时才会发现的存储问题（如文字超过列宽）”`）。
   - **出处**：`docs/tests/README.md:263`、`docs/design/type-library-pages.md:57-61`、`docs/design/db/type-library.sql`、`TC-V-FINAL-057`、`TC-V-FINAL-058`、`TC-V-CASCADE-028`、`REQ-20261213-006`。
   - **结论**：维持现状，理由同第 4.2 节第 1 条；页面上已固定加注。

### 4.3 页面体验

1. **写入操作完成后缺少明确反馈**
   - **材料**：“导入设计包”点击 `确认导入`（`web/type-library-designs.js:2059-2074`）及类型详情页点击 `确认标为不再推荐`（`web/type-library.js`）成功后，仅关闭弹窗并原地刷新内容，没有像建立底稿、保存草稿那样给出明确的操作完成提示条；本次第 8 步用户在 `18:15:01` 确认导入成功后因缺少明确反馈，于 `18:16:43`–`18:16:50` 重复做了一次预览与确认导入。
   - **出处**：`web/type-library-designs.js:2059-2074`、`web/type-library.js`、本次里程碑页面走查第 7 步记录与第 8 步日志核查（第 3.2 节）。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

2. **再次打开预演弹窗时滚动位置未复位**
   - **材料**：“定稿前预演核验”弹窗复用 `#tl-finalize-preview-modal` 容器，重新打开时未将滚动位置重置到顶部（`web/type-library-designs.js:1652-1697`）；走查第 3 步滚到底部确认定稿后，第 4 步对新设计再次打开该弹窗时仍停在底部，遮住了顶部总览横幅与前 3 张概念卡片。
   - **出处**：`web/type-library-designs.js:1652-1697`、本次里程碑页面走查第 4 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

3. **弹窗未接管键盘焦点**
   - **材料**：打开预演、确认等弹窗时未将键盘焦点移入弹窗内部，也未将 `Tab` 焦点限制在弹窗内循环；走查第 6 步打开“定稿前预演核验”弹窗后按 `Tab` 键，焦点落到了遮罩层背后的 `直接定稿` 按钮上。
   - **出处**：`web/type-library-designs.js`、`web/index.html`、本次里程碑页面走查第 6 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

4. **弹窗操作按钮不固定在底部**
   - **材料**：“导入设计包”与“定稿前预演核验”弹窗底部的“取消 / 确认”操作栏随内容一起滚动，未固定在弹窗底栏；走查第 2、3 步（12 个类型）以及第 6 步（仅 2 张概念卡片）首屏均看不到底部操作按钮。
   - **出处**：`web/index.html`、`web/styles.css`、本次里程碑页面走查第 2、3、6 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

5. **保存草稿的流程要来回滚动、成功提示在视野之外**
   - **材料**：在草稿编辑表单底部点击 `核验修改` 后，核验结果面板在下方展开但页面不自动滚动，需手动向下滚过逐行差异、静态检查、完整结构化视图和完整规范 JSON 四个长区块（约两屏）才能点到最底部的 `确认保存草稿`；点击保存后页面仍停在底部，而成功提示横幅 `已保存并经服务端读回逐字核对一致。` 渲染在表单最顶部视野之外，还需手动滚回顶部查看。
   - **出处**：`web/type-library-designs.js`（B14 面板）、本次里程碑页面走查第 5.5 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

6. **逐行差异缺少增删行数摘要**
   - **材料**：草稿保存前核验的 `1. 两份规范文本的逐行差异` 区块标题未显示“新增几行 / 删除几行 / 新文本共几行”的统计摘要，需在内层滚动框内滚到底部逐段查看。
   - **出处**：`web/type-library-designs.js`（B14 面板）、本次里程碑页面走查第 5.5 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

7. **校验内容输入框过矮**
   - **材料**：编辑表单中的“类型校验内容原文”与“字段校验内容原文”均使用 `<textarea rows="1">`（`web/type-library-designs.js:764,875`），默认仅约单行高且宽度较窄；走查第 5.4 步输入 32 字自然语言校验自动折为两行后，第一行上半部分文字被裁切遮挡。
   - **出处**：`web/type-library-designs.js:764`、`web/type-library-designs.js:875`、本次里程碑页面走查第 5.4 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

8. **长说明导致操作按钮折行，与“右上角”的提示不符**
   - **材料**：当设计说明较长时，工作台顶栏右侧的 7 个操作按钮会整排折行到标题左下方第二行，但下方空态提示仍固定写 `“请点击右上角‘+ 新建草稿’或‘导入设计包’”`。
   - **出处**：`web/type-library-designs.js`、`web/styles.css`、本次里程碑页面走查第 4、5 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

9. **空态提示未提导入**
   - **材料**：“设计管理”列表初始无任何设计时，空态提示只引导点击“+ 新建设计”，没有提到“导入设计包”。
   - **出处**：`web/type-library-designs.js`、`web/index.html`、本次里程碑页面走查第 2 步记录。
   - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

10. **定稿报告缺少项数**
    - **材料**：“定稿完成报告”左栏小标题 `本设计新定稿版本`（`web/type-library-designs.js:1838-1846`）未像预演总览那样显示版本总项数，条目较多时需人工点数。
    - **出处**：`web/type-library-designs.js:1838-1846`、本次里程碑页面走查第 3、4 步记录。
    - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

11. **类型总表的描述被截断**
    - **材料**：“类型浏览”总表中的类型描述过长时按单行省略号截断，无悬停查看全文或展开机制（如 `def/core/type_ref` 的长描述在总表页无法看全）。
    - **出处**：`web/type-library.js`、`web/styles.css`、本次里程碑页面走查第 1 步记录。
    - **结论**：纳入计划 v12 新增的第 2.11 步“页面体验修正”（2026-12-16 用户决定）。

### 4.4 流程与工具

1. **服务进程随 Antigravity 重启而退出**
   - **材料**：在 Antigravity 会话内启动的后台服务进程（`8080` `PID 41120`、`18082` `PID 45584`、`8081` `PID 45586`），在 `2026-12-15 15:15:19` Antigravity 重启时同时收到终止信号关闭，导致后续会话直接访问端口时连接被拒。
   - **出处**：本次里程碑第 1.3 节偏差 a、`/tmp/baton-m2-check/demo/logs.prev.20261215_160136/baton.log`、`logs/baton.log`。
   - **结论**：不改服务脚本。自动推进中由调度脚本启停正式服务，并以新会话启动，使服务与框架进程脱钩；自动推进可以在 Antigravity 内置终端运行，被重启中断时靠断点续跑恢复（2026-12-16 用户决定）。

2. **自主执行的范围与禁止列表**
   - **材料**：协作过程中需明确界定哪些只读检查、临时库测试与浏览器只读操作允许免确认连续自主执行，哪些高风险操作（正式库写入、停启正式服务、破坏性清理、写确认按钮点击等）必须列入禁止或前置确认清单；走查期间因浏览器每次只读截图也弹权限请求，中途新增了 `.agents/hooks/guard_demo_browser.py`（只读放行、写操作确认钩子）。
   - **出处**：`REQ-20261215-003`、主仓库本地提交 `5a2f5a2`（`.agents/hooks.json`、`.agents/hooks/guard_demo_browser.py`）。
   - **结论**：终端命令一律直接执行，禁止列表只留 `rm -rf` 及其变体。`baton-demo-browser` 不另设写入确认钩子：服务器层只放行演示端口（白名单），在 Antigravity 权限中直接放行；`agents-hooks` 分支（`5a2f5a2`）不合入并删除（2026-12-16 用户决定）。今后的钩子与护栏一律白名单：认不出的一律拦下，不设默认放行。

3. **终端沙箱的取舍**
   - **材料**：默认终端沙箱无本机回环网络访问权限（连不上 `127.0.0.1:3306`、`8080`、`8081`）、不能执行 `ps`/`lsof`、不能写主仓库 `.git` 锁文件，按“先试沙箱再提权”规则会导致连库、查进程、Git 写操作固定失败一次再请求宿主机权限；而纯本地文件核对与 Python 脚本计算在沙箱内可自动免批完成。
   - **出处**：本会话阶段 2 合入与里程碑验证各步命令执行记录。
   - **结论**：关闭终端沙箱：连库、查进程、推送都需要。

4. **GitHub 分支保护**
   - **材料**：远端仓库 `cz3pearl/baton` 的 `main` 分支目前未开启 GitHub 分支保护规则，各步工作树分支经审查后均由本地快进合并直推 `origin/main`。
   - **出处**：阶段 1.1–2.10 各步合入流程记录。
   - **结论**：开启 `main` 分支保护：禁止强推、禁止删除，不要求必须走 PR；自动推进框架的自检读取并核对保护状态。

5. **每次会话开始先查服务状态**
   - **材料**：新会话或中断恢复后，若未先只读检查目标端口与服务进程存活状态就直接启动浏览器走查或接口调用，会在中途撞上端口未监听（如 `15:34` 走查首次打开 `8081` 报 `net::ERR_CONNECTION_REFUSED`）。
   - **出处**：本次里程碑 `15:34` 断连诊断记录。
   - **结论**：纳入 AGENTS.md 新增的协作规矩（随 ops-auto 合入）：交互会话开始先用 `lsof` 查服务；自动推进中由调度脚本查与启停，模型只查不启停。

6. **进程状态以 `ps`/`lsof` 为准、数字取自命令输出**
   - **材料**：进程因外部信号退出后，`baton.pid` / `prod.pid.before` 等静态文件仍保留旧进程号（`06-restart-demo.sh` 最初按 PID 文件核对受阻，后全部改为以当次 `ps`/`lsof` 输出为准）；另在 2.9a 合入阶段曾出现凭记忆误写回放文件名的情况，此后严格规定回报与文档中的文件名、进程号、哈希、计数一律取自当次命令输出。
   - **出处**：`REQ-20261214-012`、`/tmp/baton-m2-check/scripts/04-compare.sh`、`/tmp/baton-m2-check/scripts/05-cleanup.sh`、`/tmp/baton-m2-check/scripts/06-restart-demo.sh`、`/tmp/baton-m2-check/scripts/07-start-auto.sh`。
   - **结论**：纳入 AGENTS.md 新增的协作规矩（随 ops-auto 合入）。

7. **回报必须有“与方案不一致之处”一节**
   - **材料**：里程碑验证要求每次回报显式单列“与方案/提示不一致之处”（无则写“无”），使任何过程偏差或边界调整都能被显式审视而不被淹没在长日志中。
   - **出处**：`REQ-20261215-002`。
   - **结论**：纳入 AGENTS.md 新增的协作规矩（随 ops-auto 合入）。

8. **页面走查的做法（Playwright 视觉模式、工具白名单、规则）以及原生下拉框的例外**
   - **材料**：页面走查采用绑定单一临时端口的 Playwright MCP（`baton-demo-browser`，固定视口 `1440×900`）+ 工具白名单（禁用脚本求值、控制台/网络读取、按引用点击，只用截图 + 坐标点击/滚轮/键盘）+ 行为规则（写入前核对顶栏“演示实例”副标题、确认按钮点击前逐项核对预期、先找后照做、确认前先预判）；走查第 5.3 步发现原生 `<select>` 展开菜单由操作系统绘制、键盘事件送不进去，遂专门补充例外：仅对原生下拉框允许先记录截图目标、取一次快照后用 `browser_select_option` 选择并立即截图确认。
   - **出处**：本次里程碑页面走查提示词与第 5.3 步规则补充记录。
   - **结论**：作为里程碑页面走查的标准做法写入审查规程（随 ops-auto 合入），保留原生下拉框的例外。

9. **比对点应由执行方在操作完成后自动触发，不靠人记得**
   - **材料**：第 1–7 步走查结束后，于 `18:07` 通过会话触发运行了原版 `04-compare.sh` 全库无例外比对并全部通过，但该比对点仍依赖人工发消息衔接触发且未自动固化独立快照；随后用户在清理前接着完成了第 8 步定稿，为把第 8 步的新增结果也纳入核对，又追加编写并运行了分段比对（见第 1.3 节偏差 2）。各阶段完成后的比对与快照归档应由执行脚本自动触发，不依赖人工衔接。
   - **出处**：本次里程碑第 1.3 节偏差 2、`/tmp/baton-m2-check/state/04-compare.sh.orig`、`/tmp/baton-m2-check/state/04-compare.sh.diff`。
   - **结论**：由自动推进框架承担：每步合入后的核对与里程碑停驻都由脚本触发。

### 4.5 安全机制候选

1. **服务端提供只读访问方式**
   - **材料**：服务端目前未设全局只读开关；若提供启动参数或配置项使实例以只读模式运行（统一拦截一切写接口），可在查看正式库或做只读核验时从应用层阻断误写。
   - **出处**：阶段 2 里程碑安全隔离复盘项。
   - **结论**：暂不做：正式库核对只用读接口和只读 SQL，已经够用。

2. **AI 使用对正式库只读的数据库账号**
   - **材料**：当前本机连接 MySQL 使用 `root` 账号；若为 AI 工具与核对脚本拆分专用账号（对正式库 `baton` 仅授予 `SELECT`，仅对 `baton_check_%` 临时库授予建删读写权限），可从数据库权限层彻底阻止对正式库的任何写入或删改。
   - **出处**：阶段 2 里程碑安全隔离复盘项。
   - **结论**：暂不做：同一台机器、同一个系统用户下，模型能读到服务自己的数据库凭据，拆分账号只能防误操作、挡不住绕过；误操作由自动推进中每次调用前后的整库行数与校验和比对、每步开始前的备份兜住。阶段 3 里程碑再评估。

### 4.6 外部模型协作

1. **Opus 5.5 一次往返的结果，以及只测了一个简单修改的局限**
   - **材料**：第 8 步复制 `级联：人员补充参数` 的 `ai-pack`（内含 `docs/design/types/ai-instructions.txt` 完整说明、当前两份级联草稿及外部引用类型 `def/sample/basic/person@2` 的最新定义）交给 Opus 5.5（`REQ-20261215-004`），要求为 `event#witnesses` 与 `team#members` 补上传参 `default_region = "中国"`；模型第一次输出的完整 `baton-types/2` 设计包在首次 `import/preview`（`18:14:21.295`）时即一次性通过全部格式与静态语义检查（`valid: true`，0 错误，问题清单往返 `0` 次），导入后预演与定稿一次通过。局限在于本次仅测试了“为两个字段补同一条文本字面量传参”的简单局部修改，尚未实测多类型新建互引、复杂校验表达式/动态类型定义，也未实测故意触发问题清单后的多轮修复回路。
   - **出处**：`REQ-20261215-004`、`docs/design/types/ai-instructions.txt`、`/tmp/baton-m2-check/demo/logs/baton.log`（L156–L166，见第 3.2 节）。
   - **结论**：记为“简单修改一次往返通过”；多类型互相引用、复杂校验、问题清单多轮修复，留到阶段 5 之前专门实测。

### 4.7 其他

1. **旧概念不迁移（正式库中只有预置数据）**
   - **材料**：正式库 `baton` 中的旧概念模块三张表（`concept_definition` `2` 行、`concept_version` `2` 行、`concept_element` `9` 行）仅含 Flyway `V3`、`V4` 迁移写入的预置种子概念（“目标”“作用”），无额外业务数据；步骤 `2.10`（提交 `9213825`）已将旧概念模块切换为顶栏末尾“旧概念（只读）”并以 `410 LEGACY_CONCEPT_READ_ONLY` 关闭其写接口与 `ai-pack`，旧数据不迁移至新类型库，旧代码与旧表按计划留到阶段 `9.1` 下线删除。
   - **出处**：`docs/implementation-plan-v11.md:90`、`docs/implementation-plan-v11.md:164`、`docs/implementation-plan-v11.md:238`、`docs/design/type-library-api.md:16`、`docs/design/type-library-pages.md:157-172`、`REQ-20261215-001`、`REQ-20261215-002`。
   - **结论**：确认不迁移，按计划第 9.1 步下线旧模块与旧表。

2. **Flyway 对 MySQL 9.4 的版本告警**
   - **材料**：本机 MySQL 版本为 `9.4`，Spring Boot `3.5.3` 自带的 Flyway 在每次服务启动时均输出 `WARN`：`Flyway upgrade recommended: MySQL 9.4 is newer than this version of Flyway and support has not been tested. The latest supported version of MySQL is 8.1.`（目前 `V1`–`V6` 迁移与校验均正常执行）。
   - **出处**：`logs/baton.log`（如 `2026-12-15T23:47:18.870+08:00` `PID 79704` 启动日志）、`/tmp/baton-m2-check/state/06-restart-demo-report.txt`、`server/pom.xml`。
   - **结论**：暂不处理：迁移与校验正常；升级 Flyway 要改 Spring Boot 的依赖管理，风险大于收益；出现迁移异常时再处理。
