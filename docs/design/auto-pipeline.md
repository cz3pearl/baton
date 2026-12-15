# Baton 自动推进框架设计方案（`ops-auto`）

> 依据：`AGENTS.md`、`docs/implementation-plan-v11.md`、`docs/meta-logic-v9.15.md`、`docs/process/review-checklist.md`
> 关联需求单：`REQ-20261216-001`
> 适用范围：阶段 3 起按 `docs/implementation-plan-v11.md` 逐步推进直至计划全部完成（启动前受阶段 2 复盘 C 部分用户决策门禁约束）

---

## 1. 目标、角色分工与核心原则

### 1.1 目标与三方分工

本框架通过仓库内受版本管理的本地调度脚本，驱动“方案 → 审查 → 实施 → 独立核验 → 修正循环 → 三段式合入”的闭环，按实施计划（`docs/implementation-plan-v11.md`）逐步推进。三方职责严格分离：

| 角色 | 载体 / 模型配置 | 职责范围 | 明确禁止 |
|---|---|---|---|
| **调度脚本** | `scripts/auto-pipeline.py` 及 `scripts/auto_pipeline/*`（Python 3 标准库，零第三方包） | 读取步骤队列；通过 `agy -p` 一次性无头调用各角色；在每次调用前后执行固定机械护栏（Git 引用与工作区检查、规范未改动检查、正式库只读快照核对、临时库残留核对、8080 服务存活检查）；执行固定合入三段（快进合入推送、`./bin/restart.sh`、正式库与验证台只读核对）；全量落盘运行记录与断点状态；命中停下条件时写状态文件并通过 `osascript` 发送本机桌面通知后停止 | **不做任何语义判断或自由文本猜测**；不自行越过任何护栏失败或用户决策门禁 |
| **审查者** | `Claude Opus 5.5`（High）<br>CLI 参数：`--model claude-opus-5-5-high --effort high` | 编写第一阶段方案提示词与第二阶段实施提示词；审查实施者方案；在独立只读工作树中自己拉取步骤分支、自己运行全套验证与对照检查；按 JSON Schema 输出结构化结论（`PASS` / `REVISE` / `ESCALATE_USER`）及合入后库表/用例数预期 | **不修改任何仓库文件，不提交，不推送，不操作正式库写接口** |
| **实施者** | `Gemini 4 Carbon`（High）<br>CLI 参数：`--model gemini-4-carbon-high --effort high` | 按提示词登记需求单、只读调研并产出第一阶段方案；在方案通过后于步骤专用工作树 `.worktrees/step-<slug>` 中按原子子目标实现、自测、逐个子目标单独提交并立即推送到步骤分支 | **不触碰或合入 `main`，不推送 `main`，不改写已推送提交，不修改规范文件，不触碰正式库业务表写操作** |

### 1.2 核心运行原则

1. **每次调用从干净上下文开始**：每次 `agy -p` 调用均为全新独立会话（不传 `--continue` 或 `--conversation`）。跨调用连续性**只靠文件**：仓库内的受控文档（`AGENTS.md`、实施计划、元逻辑规范、设计文档、审查规程 `docs/process/review-checklist.md`、决定记录 `docs/process/decisions.md`）以及仓库外运行目录中本步骤已落盘的提示词、方案、审查意见与核验报告。
2. **凡能自动执行的一律直接执行**：脚本及两个角色在各自职责与护栏边界内能够直接执行的命令（Git 分支推送、构建测试、临时 MySQL 库创建/验证/删除、`./bin/restart.sh`、只读接口与只读 SQL 核对），一律直接自动执行并采集真实命令输出，不把常规命令推给用户手工执行；仅在命中第 7.2 节规定的 7 类停下条件时才停下通知用户。
3. **框架本身不由内部审查者自审**：`ops-auto` 的方案、审查规程、`AGENTS.md` 修订及调度脚本实现，统一交由用户转外部审查确认后方可合入。

---

## 2. `agy` 命令行技术底座（基于本机 `v1.5.31` 实测结论）

1. **可执行文件与准确模型标识**：
   - 路径：`/Users/miao/.gemini/bin/agy`（实测版本 `1.5.31`）。
   - 审查者模型：`claude-opus-5-5-high`（显示名 `Claude Opus 5.5 (High)`）。
   - 实施者模型：`gemini-4-carbon-high`（显示名 `Gemini 4 Carbon (High)`）。
2. **推理强度 `High` 的锁定方式**：
   - `agy 1.5.31` 的模型标识已编码推理档位（`-low` / `-medium` / `-high`），同时支持命令行参数 `--effort high`。当 `--model` 与 `--effort` 档位不一致时（如 `--model claude-opus-5-5-low --effort high`），CLI 直接以退出码 `1` 报错拒绝；而在 `-p` 无头模式下斜杠命令 `/effort high` 会以退出码 `2` 报错，`settings.json` 亦不存在独立的 `"effort"` 键。
   - 因此调度脚本每次调用固定同时传入 `--model <*-high> --effort high` 及 `--disable-slash-commands`，在 CLI 入口层双重锁定 `High` 推理强度。
3. **子进程调用、输出捕获与结构化结论**：
   - 实测证明 Python `subprocess` 以 `stdin=subprocess.DEVNULL` 启动 `agy -p`，将 `stdout` 与 `stderr` 直接重定向至磁盘文件即可完整拿到干净输出，无需 `script` 伪终端，无需引入任何第三方包。
   - 全部调用统一开启 `--output-format json`：`stdout` 输出单行 JSON 信封（含 `conversation_id`、`status`、`response`、`structured_output`、`duration_seconds`、`num_turns`、`usage`、`error`、`finished_reason`），`stderr` 输出诊断与 `AGY_ERROR` 信息。
   - 对审查者的所有输出环节同时传入 `--json-schema <schema_file>`，由 CLI 强制校验并将解析后的对象写入 `structured_output`，脚本只读取固定枚举字段（如 `verdict`），不做自然语言解析。
4. **命令行自主执行权限与 `rm -rf` 硬拦截**：
   - `~/.gemini/antigravity-cli/settings.json`（及调度脚本传入的 `--settings` 会话配置兜底）统一配置：
     ```json
     {
       "$schema": "https://antigravity.google/schemas/v1/settings.json",
       "agentMode": "accept-edits",
       "toolPermission": "always-proceed",
       "artifactReviewPolicy": "always-proceed",
       "enableTerminalSandbox": false,
       "allowNonWorkspaceAccess": true,
       "permissions": {
         "deny": [
           "command(rm -rf)",
           "command(rm -fr)",
           "command(regex:.*\\brm\\s+(-[A-Za-z]*[rf][A-Za-z]*\\s+)*(-[A-Za-z]*r[A-Za-z]*f|-[A-Za-z]*f[A-Za-z]*r|--recursive)\\b.*)"
         ]
       }
     }
     ```
   - 实测确认：`toolPermission: "always-proceed"` 下终端命令无需人工批准即可自动执行（包括仓库内 `git`、`mvn`、`mysql`、`lsof` 等），同时 `permissions.deny` 优先级最高（`Deny > Ask > Allow`），任何 `rm -rf` 调用均在工具层被硬性拦截拒绝（`Matches user-configured deny rule`）。

---

## 3. 步骤队列与单步骤状态机

### 3.1 步骤队列与门禁类型（`docs/process/pipeline-queue.json`）

队列按序排列后续待推进项，每项属于以下三种类型之一：

1. **`USER_DECISION_GATE`（用户决定门禁）**：
   - **队列第 1 项固定为 `gate-stage-2-retro`**（阶段 2 里程碑复盘 C 部分的各项结论，由用户决定并落库合入 `main`）。**在该项状态变为 `RESOLVED` 之前，正式运行模式在启动时立即停下并通知用户，绝不进入阶段 `3.0`。**
2. **`PLAN_STEP`（常规计划步骤）**：
   - 如 `3.0`、`3.1`、`3.2`、`3.3`、`3.4`、`4.0`……`9.2`，走完整的两阶段状态机。
3. **`MILESTONE_GATE`（阶段里程碑门禁）**：
   - 每个阶段最后一个步骤合入完成后（如 `3.4` 之后的 `milestone-3`），脚本自动停下并通知用户进行阶段里程碑验证与复盘。

### 3.2 单步骤状态流转图

```mermaid
stateDiagram-v2
    [*] --> PREFLIGHT
    PREFLIGHT --> GEN_PLAN_PROMPT: 队列门禁放行 & 8080在线 & main==origin/main & 基线快照完成
    PREFLIGHT --> HALTED_FOR_USER: 命中门禁 / 环境护栏失败

    GEN_PLAN_PROMPT --> DRAFT_PLAN: verdict=READY (仓库与正式库零改动)
    GEN_PLAN_PROMPT --> HALTED_FOR_USER: verdict=ESCALATE_USER / 护栏或重试失败

    DRAFT_PLAN --> REVIEW_PLAN: 产出方案 & 零代码提交 & main未动
    DRAFT_PLAN --> HALTED_FOR_USER: 护栏或重试失败

    REVIEW_PLAN --> GEN_IMPL_PROMPT: verdict=PASS (正常模式)
    REVIEW_PLAN --> DRY_RUN_DONE: --dry-run-step 试运行完成截断
    REVIEW_PLAN --> DRAFT_PLAN: verdict=REVISE 且 plan_fix_round < 2
    REVIEW_PLAN --> HALTED_FOR_USER: verdict=ESCALATE_USER / 需改规范 / 产品取舍 / plan_fix_round >= 2

    GEN_IMPL_PROMPT --> IMPLEMENT: 产出有序原子子目标列表 subgoals[1..m]
    GEN_IMPL_PROMPT --> HALTED_FOR_USER: 护栏或重试失败

    IMPLEMENT --> IMPLEMENT: 当前子目标通过 4 项提交检查，推进下一子目标
    IMPLEMENT --> VERIFY_IMPL: 全部子目标均通过提交推送检查 & main未动
    IMPLEMENT --> HALTED_FOR_USER: 任一护栏失败 / 触碰规范 / 推送或调用重试后仍失败

    VERIFY_IMPL --> MERGE_STAGE_1: verdict=PASS (审查前后仓库零新提交、工作区零改动)
    VERIFY_IMPL --> FIX_LOOP: verdict=REVISE 且 impl_fix_round < 2
    VERIFY_IMPL --> HALTED_FOR_USER: verdict=ESCALATE_USER / 需改规范 / impl_fix_round >= 2 / 护栏失败

    FIX_LOOP --> VERIFY_IMPL: 实施者追加修正提交并推送 & 4 项提交检查通过
    FIX_LOOP --> HALTED_FOR_USER: 任一护栏失败 / 重试仍失败

    MERGE_STAGE_1 --> MERGE_STAGE_2: main 快进合入并推送成功 & 步骤分支/工作树已删除
    MERGE_STAGE_1 --> HALTED_FOR_USER: 非快进 / 推送重试后仍失败

    MERGE_STAGE_2 --> MERGE_STAGE_3: ./bin/restart.sh 成功 & 唯一新进程监听 8080
    MERGE_STAGE_2 --> HALTED_FOR_USER: 重启或正式库迁移失败（立即停下，不修复不改库）

    MERGE_STAGE_3 --> NEXT_STEP: 正式库表行数、Flyway、验证台根节点、只读接口全部核对一致
    MERGE_STAGE_3 --> HALTED_FOR_USER: 任一核对项不一致

    NEXT_STEP --> [*]
```

### 3.3 各状态转移明细表（输入、输出、成功条件、失败处理）

下表中 `<step_dir>` 指仓库外运行目录 `~/baton-runs/<run_id>/steps/<step_slug>/`。每次模型调用前，脚本均先执行 `ensure_8080_up()`（`lsof` 查 8080，未监听则跑 `./bin/restart.sh` 并核对）。

| 阶段状态 | 执行方 | 输入文件 | 输出文件（位于 `<step_dir>/`） | 成功条件（全部由脚本机械判定） | 失败处理 |
|---|---|---|---|---|---|
| **`0. PREFLIGHT`** | 脚本 | `docs/process/pipeline-queue.json`、主工作区 Git 状态、正式库 `baton` | `00-preflight.json`（含 `base_main_sha`、正式库全部表行数与 `flyway_schema_history` 快照、8080 监听 PID） | 1. 当前项为 `PLAN_STEP`；<br>2. 8080 端口唯一进程监听且 `/api/workbench/tree` 返回 200；<br>3. 主工作区在 `main` 分支、`git status --porcelain` 为空、`main == origin/main`；<br>4. MySQL 无残留 `baton_check_%` 临时库；<br>5. 创建/重置只读工作树 `.worktrees/review-ro`（detached at `base_main_sha`）与步骤工作树 `.worktrees/step-<slug>`（分支 `step-<slug>` at `base_main_sha`）成功 | 任一不满足 → 写 `state.json`（`HALTED_FOR_USER`），`osascript` 通知用户并退出 |
| **`1. GEN_PLAN_PROMPT`**<br>生成方案提示 | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-ro`） | 第 4.1 节审查者必读清单、`00-preflight.json` | `01-gen-plan-prompt.in.md`<br>`01-gen-plan-prompt.out.json`<br>`01-plan-prompt.md` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. `structured_output.verdict == "READY"`，`needs_spec_change == false`，`needs_product_decision == false`，且 `plan_prompt_markdown` 非空；<br>3. 调用后护栏：全仓 `git show-ref` 无任何变化、主工作区与 `review-ro` `git status --porcelain` 为空、正式库快照零变化、无 `baton_check_%` 库 | 模型调用失败（工作树未脏）→ 等 10s 重试 1 次；仍失败、`verdict == "ESCALATE_USER"` 或护栏不符 → 停下并通知用户 |
| **`2. DRAFT_PLAN`**<br>实施者出方案（轮次 `p=1..3`） | 实施者<br>（`gemini-4-carbon-high`，`cwd=.worktrees/step-<slug>`） | 第 4.1 节实施者必读清单、`01-plan-prompt.md`（若 `p>1` 另附 `03-review-plan-r<p-1>.md`） | `02-draft-plan-r<p>.in.md`<br>`02-draft-plan-r<p>.out.json`<br>`02-plan-r<p>.md` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`，`response` 非空且含“与提示不一致之处”（或“与方案不一致之处”）小节；<br>2. 第一阶段零改动护栏：`main == origin/main == base_main_sha`；主工作区与 `step-<slug>` 工作区 `git status --porcelain` 为空且 `HEAD == base_main_sha`（未提前写代码或提交）；<br>3. 正式库除本步新增/更新的 `REQ-*` 需求单行外，其余表与 `flyway_schema_history` 零变化；无 `baton_check_%` 库 | 模型调用失败且工作树未脏 → 等 10s 重试 1 次；仍失败或护栏不符 → 停下并通知用户 |
| **`3. REVIEW_PLAN`**<br>审查方案（轮次 `p=1..3`） | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-ro`） | 第 4.1 节审查者必读清单、`01-plan-prompt.md`、`02-plan-r<p>.md` | `03-review-plan-r<p>.in.md`<br>`03-review-plan-r<p>.out.json`<br>`03-review-plan-r<p>.md` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. 调用后只读护栏全部通过（同阶段 1）；<br>3. 若为 `--dry-run-step` 试运行模式：产物落盘后直接进入 `DRY_RUN_DONE` 正常退出；<br>4. 正常模式下：`needs_spec_change == false`、`needs_product_decision == false` 且 `verdict == "PASS"`（同时给出了完整的 `expected_db_delta`、`expected_workbench_cases`、`readonly_api_probes`） | • `verdict == "REVISE"` 且 `plan_fix_round < 2`：`plan_fix_round += 1`，回转 `DRAFT_PLAN`；<br>• `plan_fix_round >= 2`、`verdict == "ESCALATE_USER"`、`needs_spec_change` 或 `needs_product_decision` 为真、或重试仍失败 → 停下并通知用户 |
| **`4. GEN_IMPL_PROMPT`**<br>生成实施提示 | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-ro`） | 第 4.1 节审查者必读清单、通过的 `02-plan-r<p>.md`、`03-review-plan-r<p>.md`、本步 `req_code` | `04-gen-impl-prompt.in.md`<br>`04-gen-impl-prompt.out.json`<br>`04-impl-subgoals.json`<br>`04-impl-subgoal-<s>.md` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. `structured_output.subgoals` 为非空有序数组（每个需要独立提交并推送的子目标占 1 项，如“先提交用例/参考实现，再提交 Java 实现”拆为 2 项）；<br>3. 调用后只读护栏全部通过 | 模型调用失败 → 重试 1 次；仍失败或护栏不符 → 停下并通知用户 |
| **`5. IMPLEMENT`**<br>实施各原子子目标（`s=1..m`） | 实施者<br>（`gemini-4-carbon-high`，`cwd=.worktrees/step-<slug>`） | 第 4.1 节实施者必读清单、`02-plan-r<p>.md`、`03-review-plan-r<p>.md`、`04-impl-subgoal-<s>.md` | `05-impl-s<s>.in.md`<br>`05-impl-s<s>.out.json`<br>`05-impl-s<s>.report.md`<br>`05-impl-s<s>.guard.json` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`，回报含“与方案不一致之处”小节；<br>2. **`main` 未动护栏**：`main == origin/main == base_main_sha`，主工作区干净；<br>3. **规范未动护栏**：`base_main_sha..HEAD` 的变更文件不含 `docs/meta-logic-*.md`；<br>4. **四项提交与推送核对**（先 `git fetch origin`）：① `step-<slug>` 工作区干净；② 本地分支头 == `origin/step-<slug>`；③ 相对本轮前锚点新增提交**恰好 1 个**且提交标题含 `<step_id>`；④ 本轮前远端分支头（首轮为 `base_main_sha`）是新分支头的祖先；<br>5. 正式库业务表与 `flyway_schema_history` 零变化；无残留 `baton_check_%` 库 | • 若调用失败且工作树未脏、无新本地提交 → 等 10s 重试 1 次（推送网络失败亦允许重试 1 次）；<br>• 工作树已脏、多提交/未推送/改写历史、触碰规范或任何护栏不符 → 保留现场，立即停下并通知用户 |
| **`6. VERIFY_IMPL`**<br>审查者独立核验（轮次 `r=0..2`） | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-verify`） | 第 4.1 节审查者必读清单、`02-plan-r<p>.md`、`03-review-plan-r<p>.md`、`05-impl-*.report.md`（及历史 `06-verify-*.md`、`07-fix-*.report.md`）、检出 `origin/step-<slug>` 的独立只读工作树 | `06-verify-r<r>.in.md`<br>`06-verify-r<r>.out.json`<br>`06-verify-r<r>.md`<br>`06-verify-r<r>.guard.json` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. **独立核验只读护栏**：调用前后 `git show-ref` 全仓引用零变化（无任何新提交，`main` 与 `step-<slug>` 均未移动）；主工作区、`step-<slug>`、`review-verify` 的 `git status --porcelain` 均为空；正式库快照零变化；无残留 `baton_check_%` 库；<br>3. `needs_spec_change == false`、`needs_product_decision == false` 且 `verdict == "PASS"` | • `verdict == "REVISE"` 且 `impl_fix_round < 2`：转入 `FIX_LOOP`；<br>• `verdict == "REVISE"` 且 `impl_fix_round >= 2`（已修正两轮仍未通过）：立即停下并通知用户；<br>• `ESCALATE_USER` / 需改规范 / 产品取舍 / 护栏或重试失败 → 停下并通知用户 |
| **`7. FIX_LOOP`**<br>修正提交（`r=1..2`） | 实施者<br>（`gemini-4-carbon-high`，`cwd=.worktrees/step-<slug>`） | 第 4.1 节实施者必读清单、`02-plan-r<p>.md`、`06-verify-r<r-1>.md` 及 `fix_subgoals` | `07-fix-r<r>-s<s>.in.md`<br>`07-fix-r<r>-s<s>.out.json`<br>`07-fix-r<r>-s<s>.report.md`<br>`07-fix-r<r>-s<s>.guard.json` | 与阶段 `5. IMPLEMENT` 的 5 项机械成功条件完全相同（每一轮修正的每个原子子目标必须作为**全新提交**追加在原 `origin/step-<slug>` 之上并立即推送，严禁 `amend` 或 `push --force`），完成后 `impl_fix_round += 1` 并转回 `VERIFY_IMPL` | 与阶段 `5. IMPLEMENT` 相同：失败且现场未脏仅重试 1 次，任何护栏不符立即停下通知用户 |
| **`8①. MERGE_STAGE_1`**<br>快进合入与清理 | 脚本 | 主工作区、`origin/step-<slug>`（已核验哈希 `verified_sha`）、本步 `req_code` | `08-merge-stage1.log` | 1. `git fetch origin` 后确认 `main == origin/main == base_main_sha`，`origin/step-<slug> == verified_sha`；<br>2. `git merge --ff-only origin/step-<slug>` 成功；<br>3. `git push origin main` 成功（远端 `origin/main == verified_sha`）；<br>4. 删除远端 `step-<slug>`、`.worktrees/step-<slug>`、本地 `step-<slug>` 及 `.worktrees/review-verify`；<br>5. `req-cli.py update --status COMPLETED --delivery ...` 成功，并记录重启前正式库快照 `08-pre-restart-db.json` | 非快进直接停下（绝不 merge commit 或 rebase）；`git push` 失败等 5s 重试 1 次，仍失败停下并通知用户 |
| **`8②. MERGE_STAGE_2`**<br>重启正式服务 | 脚本 | `./bin/restart.sh`、`logs/baton.log` | `08-merge-stage2.log` | 1. `./bin/restart.sh` 退出码 `0`；<br>2. 当次 `ps` 与 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 确认**恰好 1 个** `baton-0.0.1-SNAPSHOT.jar` 进程在线且监听 8080（PID 与重启前不同）；<br>3. 启动日志无迁移失败或 MySQL 严格模式报错 | **迁移或重启失败立即停下并通知用户，绝不尝试修复，绝不手工改库** |
| **`8③. MERGE_STAGE_3`**<br>正式库与服务只读核对 | 脚本 | 正式库 `baton`、`08-pre-restart-db.json`、`03-review-plan` 中的 `expected_db_delta` / `expected_workbench_cases` / `readonly_api_probes` | `08-merge-stage3.json` | **全程不调任何业务写接口**：<br>1. `flyway_schema_history` 最后一条版本等于 `expected_db_delta.latest_flyway_version` 且 `success == 1`；<br>2. 未声明变更的既有表行数与 `08-pre-restart-db.json` 逐表相等，声明的新表及种子行数与 `expected_db_delta` 逐项相等；<br>3. `GET /api/workbench/tree` 与 `readonly_api_probes` 全部返回 `200`，根节点用例数等于 `expected_workbench_cases`；<br>4. 运行验证台根节点（`POST /api/workbench/run {"nodeId":"root"}`）`failedCases == 0` 且 `passedCases == expected_workbench_cases`；<br>5. 跑完验证台根节点后再次查正式库全部表行数，与第 2 步逐表完全相等 | 任一核对项不符 → 立即停下并通知用户（不自动回滚或改库） |
| **`9. NEXT_STEP`** | 脚本 | `docs/process/pipeline-queue.json`、`state.json` | 更新 `state.json` | 将本步骤记为 `COMPLETED`，推进至队列下一项；若下一项为 `MILESTONE_GATE` 或 `USER_DECISION_GATE` 则停下通知用户，若队列全部完成则发完成通知并退出 | 队列文件异常 → 停下并通知用户 |

---

## 4. 两个角色每次调用的必读文件清单与提示词模板

### 4.1 每次调用必读文件清单

由于每次 `agy -p` 从干净上下文开始，提示词开头固定注入必读文件清单，要求模型先读取再行动（不得读 `docs/draft/` 作为依据）：

1. **两个角色共同必读（每次调用均必读）**：
   - `AGENTS.md`（全文，含工作原则、需求闭环、规范依据与自动推进规矩）
   - `docs/implementation-plan-v11.md`（总览、当前阶段与当前步骤所在节、第五节测试设计、第六节验证台设计、第八节每一步的统一做法）
   - `docs/meta-logic-v9.15.md`（版本说明，以及当前步骤“规范”列指向的章节及关联规则；`AGENTS.md` 第 5 节写明的唯一规范依据）
   - `docs/process/decisions.md`（历次由用户拍板的规范澄清、产品取舍与里程碑复盘决定；若文件存在则全文必读）
   - `docs/tests/README.md`（用例文件格式、各层能力输入/结果/错误码约定、`casecheck.py` 与临时库验证命令）
2. **按步骤领域附加必读（由脚本根据步骤所属模块及审查者生成的提示词列出）**：
   - 交换格式与导入导出相关：`docs/design/exchange-format.md`、`docs/design/import-export.md`、`docs/design/types/builtin.json`、`docs/design/types/samples.json`、`docs/design/types/goal.json`
   - 库表、迁移与存储相关：`docs/design/db-schema.md`、`docs/design/db/type-library.sql`
   - 接口与页面相关：`docs/design/type-library-api.md`、`docs/design/type-library-pages.md`
3. **角色专属必读**：
   - **审查者每次调用额外必读**：`docs/process/review-checklist.md`（全文逐项对照核查），以及当前步骤在运行目录 `<step_dir>/` 中已产出的全部历史记录文件（`01`～`07`）。
   - **实施者每次调用额外必读**：运行目录 `<step_dir>/` 中当前阶段对应的提示词文件（`01-plan-prompt.md` / `04-impl-subgoal-<s>.md`）以及已通过的方案与审查意见（`02-plan-r<p>.md`、`03-review-plan-r<p>.md`、修正轮时的 `06-verify-r<r-1>.md`）。

### 4.2 调用命令模板与提示词骨架

#### A. CLI 子进程调用模板（Python 列表参数，不经 shell 拼接）

```python
cmd = [
    "/Users/miao/.gemini/bin/agy",
    "-p", prompt_text,
    "--model", model_slug,          # 审查者: "claude-opus-5-5-high" | 实施者: "gemini-4-carbon-high"
    "--effort", "high",
    "--output-format", "json",
    "--print-timeout", f"{timeout_seconds}s",
    "--disable-slash-commands",
    "--settings", session_settings_json_path,
]
if json_schema_path is not None:
    cmd.extend(["--json-schema", json_schema_path])
```

#### B. 审查者提示词模板（以 `VERIFY_IMPL` 独立核验为例）

```markdown
你是 Baton 自动推进框架中的独立审查者（只读角色）。
当前工作目录：`/Users/miao/Work/me/baton/.worktrees/review-verify`（已检出远端分支 `origin/step-{{STEP_SLUG}}`，提交 `{{BRANCH_SHA}}`；基线 `origin/main` 为 `{{BASE_MAIN_SHA}}`）。

## 硬性边界（调度脚本将在你退出后做机械校验，违反任一条整步立即停机）
1. 严禁修改、新建或删除仓库工作树内的任何文件；严禁执行 `git commit`、`git push`、`git checkout`、`git reset` 等任何改变仓库状态或引用的命令；需要写临时核对脚本时，只能在 `/tmp/baton-review-{{RUN_ID}}-{{STEP_SLUG}}/` 下编写和运行。
2. 严禁向 8080 正式服务的任何写接口发请求，严禁对正式库 `baton` 执行任何写 SQL，严禁启动连接正式库 `baton` 的服务实例。
3. MySQL 实测必须使用 `baton_check_` 开头的独立临时库，验证完毕后必须 `DROP DATABASE` 并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认输出为空。
4. 禁止使用 `rm -rf`。

## 第一步：检查服务并通读必读文件
1. 先执行 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 确认 8080 服务在线（未在线则执行 `/Users/miao/Work/me/baton/bin/restart.sh` 并核对）。
2. 依次完整读取：
   - `/Users/miao/Work/me/baton/AGENTS.md`
   - `/Users/miao/Work/me/baton/docs/process/review-checklist.md`
   - `/Users/miao/Work/me/baton/docs/process/decisions.md`（若存在）
   - `/Users/miao/Work/me/baton/docs/implementation-plan-v11.md`（重点看步骤 `{{STEP_ID}}`）
   - `/Users/miao/Work/me/baton/docs/meta-logic-v9.15.md`（对应章节）
   - 本步历史记录：`{{STEP_DIR}}/02-plan-r{{PLAN_ROUND}}.md`、`{{STEP_DIR}}/03-review-plan-r{{PLAN_ROUND}}.md`、实施回报 `{{IMPL_REPORT_PATHS}}`

## 第二步：独立核验（不以实施者回报为准，全部自己执行并取当次输出）
1. 运行 `git log --stat {{BASE_MAIN_SHA}}..HEAD` 与 `git diff {{BASE_MAIN_SHA}}..HEAD`，逐个提交、逐行审查代码与测试。
2. 按 `docs/process/review-checklist.md` 逐项独立实测并核对：
   - `mvn -f server/pom.xml test`
   - `./bin/check.sh`
   - 在临时库 `baton_check_rev_{{STEP_UNDERSCORE}}` 上运行 `@Tag("mysql")` 测试并删库确认
   - `python3 docs/tests/tools/casecheck.py --reference`
   - 对照参考实现或 `/tmp` 下的独立反例脚本交叉验证；核对反例测试能否真抓到缺陷。
3. 核对实施者回报中的每个文件名、哈希、计数是否与你实测一致，且是否包含“与方案不一致之处”一节。

## 第三步：按 JSON Schema 输出结构化结论
- 若全部通过：`verdict = "PASS"`；
- 若存在明确技术缺陷且无需改规范、无需用户做产品取舍：`verdict = "REVISE"`，并在 `fix_subgoals` 中给出下一轮修正的原子子目标提示词（要求追加新提交、说明带 `{{STEP_ID}}`，严禁改写已推送提交）；
- 若发现需要修改 `docs/meta-logic-*.md` 规范（置 `needs_spec_change = true`），或存在两种做法都说得通的产品取舍（置 `needs_product_decision = true`）：`verdict = "ESCALATE_USER"`。
报告正文末尾必须包含“与提示不一致之处”一节（无则写“无”），所有数字、哈希、进程号必须直接取自你本次命令的原始输出。
```

#### C. 实施者提示词模板（第一阶段出方案 & 第二阶段单子目标实施）

- **第一阶段（`DRAFT_PLAN`）模板核心段落**：
  - 绑定工作目录 `/Users/miao/Work/me/baton/.worktrees/step-{{STEP_SLUG}}`；
  - 第一步查 `lsof` 8080，用 `python3 scripts/req-cli.py create --raw "<本提示词全文>"` 原话全文登记需求单（方案修订轮用 `req-cli.py update` 更新同一单，严禁重复建单）；
  - 第二步通读必读文件与相关现有代码；
  - 第三步复述本步做什么、不做什么，输出完整方案（若发现规范漏洞或产品两可取舍，明确列出问题，绝不自行猜测决定）；
  - 硬性约束：本阶段只出方案，**严禁修改或新建任何仓库文件，严禁 `git commit` 或 `git push`，严禁触碰 `main` 或正式库业务表**；末尾必含“与提示不一致之处”一节。
- **第二阶段（`IMPLEMENT` / `FIX_LOOP` 单原子子目标）模板核心段落**：
  - 绑定工作目录 `/Users/miao/Work/me/baton/.worktrees/step-{{STEP_SLUG}}`（分支 `step-{{STEP_SLUG}}`）；
  - 明确仅实现当前原子子目标 `subgoal {{S}}/{{M}}`（如子目标 1 仅提交用例与参考实现，子目标 2 仅提交产品代码与测试）；
  - 提交前按要求跑通 `mvn test`、`./bin/check.sh`（涉及 `web/` 或接口时必跑）、`baton_check_` 临时库上的 `@Tag("mysql")` 测试（用完删库并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认）、`casecheck.py --reference`，并批判性核查 `git status` 与完整 `git diff`；
  - 恰好形成 **1 个新提交**（提交说明首行含步骤号 `{{STEP_ID}}`，修正轮严禁 `--amend`），并立即执行 `git push -u origin step-{{STEP_SLUG}}`；
  - 硬性禁止：严禁切换或触碰 `main`、严禁推送 `main`、严禁修改 `docs/meta-logic-*.md`、严禁使用 `rm -rf`、严禁在正式库执行 `db.*`/`library.*` 或启动连正式库的额外实例；回报中的文件名、进程号、哈希、计数一律直接取自当次命令输出，末尾必含“与方案不一致之处”一节。

---

## 5. 工作区隔离与机械防篡改机制

### 5.1 审查者独立核验且不改仓库的双重保证

1. **物理工作树隔离**：
   - 方案阶段（`GEN_PLAN_PROMPT`、`REVIEW_PLAN`、`GEN_IMPL_PROMPT`）：审查者在 `.worktrees/review-ro`（基于 `base_main_sha` 的 detached HEAD 工作树）运行，与主工作区和实施工作树物理分离。
   - 实施核验阶段（`VERIFY_IMPL`）：脚本先 `git fetch origin --prune`，在全新的独立工作树 `.worktrees/review-verify` 中以 `--detach` 方式检出远端真实推送头 `origin/step-<slug>`。审查者看到的是**远端已推送的真实快照**，不共享实施者工作树中的任何本地状态。
2. **调用前后全仓引用与工作区快照比对**：
   - 调用审查者前，脚本采集：
     - `refs_before = git -C /Users/miao/Work/me/baton show-ref`（加上 `git ls-remote --heads origin`）；
     - 主工作区、`.worktrees/step-<slug>`、审查工作树三处的 `git status --porcelain`；
     - 正式库 `baton` 表行数与 `flyway_schema_history` 快照。
   - 调用审查者后，脚本立即复查上述全部指标：只要出现任何新提交、任何分支引用移动、主工作区或审查工作树有任何未提交改动或未忽略杂物、正式库任何表变化、或残留 `baton_check_%` 临时库，立即判定护栏失败并停机通知用户。

### 5.2 实施者不得改动 `main` 及提交规范的机械核对

1. **`main` 锚定核对（每轮前后必查）**：
   - 步骤开始时记录 `base_main_sha = git rev-parse origin/main`。
   - 在实施者的**每一次**调用（`DRAFT_PLAN`、`IMPLEMENT` 的每个子目标、`FIX_LOOP` 的每个子目标）前后，脚本均核对：
     - `git -C /Users/miao/Work/me/baton symbolic-ref --short HEAD == "main"`；
     - `git -C /Users/miao/Work/me/baton rev-parse main == base_main_sha`；
     - `git -C /Users/miao/Work/me/baton rev-parse origin/main == base_main_sha`（先 `git fetch origin`）；
     - 主工作区 `git -C /Users/miao/Work/me/baton status --porcelain == ""`。
2. **每轮实施后的四项提交与推送核对**：
   - 在 `IMPLEMENT` 和 `FIX_LOOP` 的每轮调用返回后，脚本先 `git fetch origin`，然后逐项核对：
     1. **工作区干净**：`git -C .worktrees/step-<slug> status --porcelain` 为空；
     2. **本地分支头等于远端分支头**：`git -C .worktrees/step-<slug> rev-parse HEAD == git rev-parse refs/remotes/origin/step-<slug>`（无本地积压未推送提交）；
     3. **新增提交恰好一个，且说明带步骤号**：`git rev-list --count <prev_anchor>..HEAD == 1`，且 `git log -1 --format=%s HEAD` 含当前步骤号 `<step_id>`；
     4. **远端原分支头是新分支头的祖先**：`git merge-base --is-ancestor <prev_anchor> HEAD` 返回 `0`（首次推送前 `prev_anchor = base_main_sha`，其后每轮 `prev_anchor = 上一轮核对记录的 origin/step-<slug>`，从数学上杜绝 `amend`、变基改写历史和强制推送）。

---

## 6. 仓库外运行记录、上限控制与断点续跑

### 6.1 运行目录结构（仓库之外：`~/baton-runs/`）

所有运行态日志、提示词输入、模型完整输出、护栏快照均存放在仓库之外的 `~/baton-runs/<YYYYMMDD-HHMMSS>/`（同时维护符号链接 `~/baton-runs/latest`），绝不污染 Git 仓库：

```text
~/baton-runs/
  latest -> 20261216-090000
  20261216-090000/
    run-config.json                 # 启动参数、模式（run / dry-run-step）、agy 版本、超时配置
    state.json                      # 原子更新的状态机断点文件（当前步骤、阶段、轮次、锚点哈希、停下原因）
    pipeline.log                    # 调度器时间线主日志
    calls.jsonl                     # 每次 agy / git / restart 调用的摘要索引（调用序号、角色、模型、退出码、耗时、输入输出路径）
    steps/
      3.0/
        00-preflight.json
        01-gen-plan-prompt.in.md    # 完整输入提示词
        01-gen-plan-prompt.out.json # agy stdout 完整 JSON（含 conversation_id、response、structured_output、usage）
        01-gen-plan-prompt.err.log  # agy stderr 完整输出
        01-gen-plan-prompt.meta.json# 开始/结束时间戳、耗时秒数、退出码、命令行参数
        01-plan-prompt.md           # 提取出的第一阶段提示词正文
        02-draft-plan-r1.in.md
        02-draft-plan-r1.out.json
        02-draft-plan-r1.err.log
        02-draft-plan-r1.meta.json
        02-plan-r1.md
        03-review-plan-r1.in.md
        03-review-plan-r1.out.json
        03-review-plan-r1.err.log
        03-review-plan-r1.meta.json
        03-review-plan-r1.md
        ...                         # 04 ~ 08 各阶段完整输入、输出、退出码、耗时与护栏核对快照
```

### 6.2 上限与重试参数

| 控制项 | 设定值 | 超限或失败行为 |
|---|---|---|
| 单步骤方案修订轮数上限 | 最多修正 **2 轮**（初次方案 + 最多 2 次方案修订） | 第 3 次审查方案仍不为 `PASS` → 立即写状态文件、`osascript` 通知用户并停止 |
| 单步骤代码修正轮数上限 | 最多修正 **2 轮**（初次实施 + 最多 2 轮 `FIX_LOOP`） | 第 2 轮修正后 `VERIFY_IMPL` 仍不为 `PASS` → 立即写状态文件、`osascript` 通知用户并停止 |
| 单次 `agy -p` 调用超时 | 生成提示词 `15m`（`900s`）；出方案/审方案 `25m`（`1500s`）；实施/独立核验 `45m`（`2700s`）。通过 `--print-timeout` 传入，外层 Python `subprocess` 另加 `+60s` 硬超时销毁进程树兜底 | 超时记为本次调用失败（`rc=3` / `TimeoutExpired`），按下方重试规则处理 |
| 模型调用、认证或推送失败重试 | **仅重试 1 次**（间隔 `10s`；Git 远端推送/拉取间隔 `5s`） | 只读阶段可直接重置只读工作树后重试 1 次；写工作树的实施阶段**仅当工作树干净且无未推送本地提交时**才自动重试 1 次，若工作树已产生局部修改或本地提交则不盲目重跑；重试 1 次后仍失败 → 立即写状态文件、`osascript` 通知用户并停止 |

### 6.3 断点续跑机制（`--resume`）

1. **原子断点持久化**：每完成一次状态转移（或停下退出前），脚本先写入 `state.json.tmp` 并 `fsync`，再原子替换为 `state.json`。`state.json` 完整记录：`step_id`、`phase`、`plan_fix_round`、`impl_fix_round`、`subgoal_index`、`req_code`、`base_main_sha`、`prev_branch_anchor_sha`、`verified_branch_sha`、`expected_db_delta`、`expected_workbench_cases`、`status`（`RUNNING` / `HALTED_FOR_USER` / `COMPLETED`）、`halt_reason`。
2. **续跑恢复流程**（`python3 scripts/auto-pipeline.py --resume ~/baton-runs/<run_id>`）：
   - 脚本读取 `state.json`；绝不重跑已完成并落盘的前序阶段；
   - 先执行 `PREFLIGHT` 环境一致性复核（8080 监听、`git fetch origin`、正式库只读连通）：
     - **情形 A（用户已完成门禁或拍板决策）**：若上次因 `USER_DECISION_GATE`、`MILESTONE_GATE` 或 `ESCALATE_USER` 停下，用户已将决定写入 `docs/process/decisions.md`（或更新规范、`pipeline-queue.json`）并合入 `origin/main`：
       - 若当前步骤尚处于实施前（`PREFLIGHT` ～ `GEN_IMPL_PROMPT`，步骤分支尚无提交），脚本自动将 `base_main_sha` 更新为最新 `origin/main`，重建 `.worktrees/review-ro` 与 `.worktrees/step-<slug>` 后从断点状态继续（若因方案分歧拍板，则从 `DRAFT_PLAN` 注入新 `decisions.md` 继续）；
       - 若步骤分支已有实施提交且 `origin/main` 在停机期间前进了，脚本不自动变基改写已推送分支，停下提示用户确认处理方式。
     - **情形 B（瞬时网络/配额/认证恢复后续跑）**：脚本核对当前 `main == origin/main == base_main_sha`、步骤工作树干净且 `HEAD == origin/step-<slug> == prev_branch_anchor_sha` 后，直接从停下的那个 `phase`（及 `subgoal_index`）继续执行。
     - **情形 C（现场不满足该阶段前置不变量）**：如工作树仍有未提交脏文件或本地未推送提交，脚本拒绝盲目续跑，打印精确的不一致项并保持 `HALTED_FOR_USER`。

---

## 7. 规矩与停下条件的逐条保障矩阵

### 7.1 第二节 12 条已定规矩的保障方式

| 编号与规矩 | 脚本机械保证 | 审查者核对 | 实施者遵守 |
|---|---|---|---|
| **1. 两阶段**（先出方案，审过再实现；核验通过才合入） | 状态机硬编码顺序 `DRAFT_PLAN → REVIEW_PLAN(PASS) → IMPLEMENT → VERIFY_IMPL(PASS) → MERGE`；`DRAFT_PLAN` 后强制校验步骤分支零提交、工作区干净，未获 `PASS` 绝不进入 `IMPLEMENT` 或 `MERGE` | `REVIEW_PLAN` 逐项审方案；`VERIFY_IMPL` 独立跑通验证后才给 `PASS` | 第一阶段只出方案不改文件；第二阶段严格按获批方案及审查调整项实现 |
| **2. 每个子目标单独提交并推送**（实施、每轮修正、文档/规范各自提交并即推；`main` 只快进；计划外单独分支；禁合并子目标、禁改写已推提交、禁强推、禁积压未推提交；每轮后核对四项） | `GEN_IMPL_PROMPT` 拆出原子子目标数组，脚本按子目标逐轮调用并在**每轮后机械核对四项**：①工作区干净；②本地头==远端头；③新增提交恰好 1 个且说明带步骤号；④原远端头是新头祖先；合入固定 `git merge --ff-only` | `GEN_IMPL_PROMPT` 将文档/用例与代码实现拆成独立原子子目标；`VERIFY_IMPL` 核查每个提交的 `git show` 是否与单一子目标一一对应、无夹带计划外改动 | 每个子目标完成后单独 `git commit`（带步骤号）并立即 `git push`；修正轮一律追加新提交，绝不 `--amend` 或 `--force` |
| **3. 合入分三段**（①快进合入推 `main` 删分支工作区；②`./bin/restart.sh`；③正式库、Flyway、验证台根节点、只读接口 200 核对，期间不发写请求） | 三段全部由脚本自身机械执行（不交模型执行）：`--ff-only` + `push` + 清理 → `./bin/restart.sh` + `ps`/`lsof` 唯一新进程校验 → 只读 SQL 比对基线与 `expected_db_delta` + `GET` 只读接口 + 验证台根节点回归 + 前后表行数复核 | 在 `REVIEW_PLAN` 结构化输出中准确填写该步 `expected_db_delta`、`expected_workbench_cases` 与 `readonly_api_probes` | 实施者不执行合入、不碰 `main` |
| **4. 正式库安全**（`db.*`/`library.*` 绝不在正式库跑；MySQL 验证用 `baton_check_` 临时库用完删并确认；验证不起连正式库实例；正式库迁移失败立停不修不改库） | 每次调用前后只读比对正式库业务表行数与 `flyway_schema_history`（任何意外变化立停），并执行 `SHOW DATABASES LIKE 'baton_check_%'` 确认输出为空；核对无额外连正式库进程；`MERGE_STAGE_2` 迁移/重启失败立即停机报警，无任何自动修复分支 | 独立核验自建 `baton_check_rev_*` 临时库测试并在退出前删库确认；审查新代码确认无直连正式库跑测试能力的隐患 | 自测 MySQL 一律用 `baton_check_*` 临时库，用完删库并用 `SHOW DATABASES` 确认；绝不起连正式库的测试实例 |
| **5. 回报**（文件名/进程号/哈希/计数直接取自当次命令输出；进程状态以当次 `ps`/`lsof` 为准；必有“与方案/提示不一致之处”一节） | 脚本自身的进程检查只调当次 `ps`/`lsof`（不读 `.pid` 文件）；脚本机械校验每次角色输出包含“与方案不一致之处”或“与提示不一致之处”标题 | `VERIFY_IMPL` 将实施者回报中的哈希、测试计数、文件名与自己当次命令输出逐项核对，不符则判 `REVISE`；审查者自身报告同样遵守 | 所有数字、哈希、文件名、进程号均从当次命令输出直接摘录，不凭记忆写；每次回报末尾固定写出该节（无则写“无”） |
| **6. 每次调用开始先用 `lsof` 查 8080**（无监听则执行 `./bin/restart.sh` 并核对） | 脚本在每次启动角色调用前先机械执行 `lsof -nP -iTCP:8080 -sTCP:LISTEN`，未监听则自动跑 `./bin/restart.sh` 并用 `ps`/`lsof` + `/api/workbench/tree` 核对就绪；同时写入角色提示词第一步 | 调用开始先确认 8080 监听状态 | 调用开始先确认 8080 监听状态（需用 `req-cli.py` HTTP 接口登记需求单） |
| **7. 自主执行**（终端命令自动执行无需人工批准；禁止 `rm -rf`；`~/.gemini/antigravity-cli/settings.json` 单独配置） | `~/.gemini/antigravity-cli/settings.json`（及 `--settings`）配置 `toolPermission: "always-proceed"` + `permissions.deny` 硬性拦截 `rm -rf` / `rm -fr` 及正则变体（CLI 工具层直接拒绝）；脚本自身代码亦不使用 `rm -rf` | 提示词明令禁止 `rm -rf`；审查新增脚本/测试确认不含 `rm -rf` | 全程自主执行验证命令，绝不调用 `rm -rf`（删工作树用 `git worktree remove`，删临时目录用受控 Python 或精确文件清理） |
| **8. 需求单按 `AGENTS.md` 第 3 节原话全文登记** | 脚本在 `DRAFT_PLAN` 后核对 `baton.requirement` 表已存在对应本步的新需求单且 `raw_description` 与 `01-plan-prompt.md` 一致；在 `MERGE_STAGE_1` 合入后由脚本调用 `req-cli.py update --status COMPLETED` 收尾 | 核对实施者未重复噪音建单、需求单编号与实施记录一致 | 第一阶段收到方案提示词第一时间原话一字不漏 `req-cli.py create`；澄清/修正更新同一单 `update` |
| **9. 页面类步骤**（日常验证不用截图，按“目标合理、方案与目标一致、实施与方案一致”核对；真实页面走查用 `baton-demo-browser` 做法且只在临时库演示实例进行） | 常规步骤不挂载 `chrome-devtools` 写正式端口；里程碑阶段脚本自动停在 `MILESTONE_GATE` 交由临时库隔离环境执行 | 审查页面类步骤时核对页面设计文档的目标 `G*`、区块 `B*`、接口字段映射及 `ConsoleSmokeTest` 逐区块断言，不要求截图 | 在页面设计文档续写目标与区块映射，编写 `ConsoleSmokeTest` 逐项断言并确保可点击元素满足 `AGENTS.md` 第 4 节 |
| **10. 规范（`docs/meta-logic-*.md`）的任何修改都必须由用户决定** | 脚本在每轮调用后执行 `git diff --name-only base_main_sha..HEAD` 与主工作区检查，一旦发现 `docs/meta-logic-*.md` 被新增/修改/删除/重命名，或审查者输出 `needs_spec_change == true`，立即停机并通知用户 | 发现实现受阻于规范措辞或疑似规范漏洞时，严禁让实施者顺手改规范，必须置 `needs_spec_change = true`、`verdict = "ESCALATE_USER"` | 严禁修改任何 `docs/meta-logic-*.md`；发现规范疑问立即在回报中上报 |
| **11. 审查者独立核验**（自己拉分支、自己跑检查；能用参考实现或独立脚本对照的就对照；不以实施者回报为准） | 脚本为审查者创建指向 `origin/step-<slug>` 的独立工作树 `.worktrees/review-verify`，并开启 `--output-format json`（可按需留存 `stream-json` 或命令记录）保存完整核验轨迹 | 在 `.worktrees/review-verify` 亲自执行全套测试、临时库测试、`casecheck.py --reference`，以及参考实现/`/tmp` 独立脚本交叉比对 | 提供可复现的验证命令与真实输出供交叉核对 |
| **12. 合入前的完整验证照旧**（`mvn test`、`./bin/check.sh`、临时 MySQL `@Tag("mysql")`、`casecheck.py --reference` 及该步特定核对） | 脚本在提示词模板与 `review-checklist.md` 中固化必跑项，并在 `MERGE_STAGE_3` 再次于正式服务上实跑验证台根节点全量用例 | `VERIFY_IMPL` 逐项实跑这四项及步骤专属核对（如 `lang.*` 纯 Jackson 编译、回放文件未变等），缺一不可，任一失败判 `REVISE` | 提交推送前在步骤工作树逐项跑通全部验证并在回报中贴出真实汇总行 |

### 7.2 第三节 7 类必须停下并通知用户的情况

一旦命中下表任一情况，调度脚本**立即执行统一停机动作**：
① 将精确停下原因、当前状态、现场路径写入 `~/baton-runs/<run_id>/state.json`（`status = "HALTED_FOR_USER"`）与 `HALTED.md`；
② 调用 macOS 原生通知：
`osascript -e 'display notification "<步骤号与简要原因>" with title "Baton 自动推进已停下" subtitle "<停下类别>" sound name "Glass"'`；
③ 以非零状态码（里程碑/门禁正常停驻用专用退出码 `10`，异常护栏停机用 `20`）立即退出进程，**绝不自行越过**。

| 必须停下并通知用户的情况 | 触发与识别方式（谁发现、脚本怎样拦截） |
|---|---|
| **1. 需要修改规范** | ① 审查者结构化输出 `needs_spec_change == true`；或 ② 脚本机械检测到任何工作树触碰了 `docs/meta-logic-*.md` |
| **2. 方案中有需要产品取舍、两种做法都说得通的问题** | 审查者在 `GEN_PLAN_PROMPT`、`REVIEW_PLAN` 或 `VERIFY_IMPL` 中输出 `needs_product_decision == true` 或 `verdict == "ESCALATE_USER"` |
| **3. 同一步骤修正两轮仍不通过** | 脚本计数器机械判定：`plan_fix_round >= 2` 后 `REVIEW_PLAN` 仍返回 `REVISE`，或 `impl_fix_round >= 2` 后 `VERIFY_IMPL` 仍返回 `REVISE` |
| **4. 任何护栏失败、正式库迁移失败、测试无法修好** | 脚本在任意阶段前后检测到：`main` 变动、四项提交推送检查不符、只读角色改动仓库、正式库意外变化、残留 `baton_check_%` 库、`MERGE_STAGE_2` 重启/Flyway 迁移失败、`MERGE_STAGE_3` 只读核对不符 |
| **5. 推送、认证或模型调用失败（重试一次后仍失败）** | 脚本对满足安全重试条件的 `agy -p` 调用或 `git fetch/push` 自动重试 1 次后退出码仍非 `0`（或 JSON `status != "SUCCESS"`） |
| **6. 每个阶段结束时的里程碑验证与复盘（及前置用户决定门禁）** | 脚本推进到 `pipeline-queue.json` 中的 `USER_DECISION_GATE`（如首项 `gate-stage-2-retro`）或 `MILESTONE_GATE`（如 `milestone-3`～`milestone-9`）且状态未标为 `RESOLVED` |
| **7. 状态无法判断的任何情况** | JSON Schema 解析缺失或字段非法、实施失败后工作树处于半改动脏状态/存在未推送本地提交、断点续跑时现场与 `state.json` 锚点不一致、未预期的系统异常 |

---

## 8. 脚本在仓库中的位置与文件组成（第二阶段实现清单）

本轮（第一阶段）不写框架代码；第二阶段获批后在仓库中按以下结构落地：

```text
scripts/
  auto-pipeline.py                    # CLI 入口（支持 --dry-run-step 3.0、--run、--step <id>、--resume <run_dir|latest>、--status）
  auto_pipeline/
    __init__.py
    config.py                         # 常量、模型标识（claude-opus-5-5-high / gemini-4-carbon-high）、超时与重试上限、路径定义
    agy_runner.py                     # agy -p 子进程封装（文件重定向、超时进程树清理、JSON 信封校验、安全单次重试、落盘 meta/in/out/err）
    guards.py                         # 机械护栏集（8080 lsof 检查与重启、main 锚定、四项提交推送检查、只读工作树快照、正式库只读快照、baton_check_% 检查）
    worktrees.py                      # .worktrees/review-ro、.worktrees/step-<slug>、.worktrees/review-verify 的创建、重置与清理（禁用 rm -rf）
    merger.py                         # 合入三段（快进合入推送与清理、./bin/restart.sh、正式库+Flyway+验证台根节点+只读接口核对）
    prompts.py                        # 各阶段提示词组装器（注入必读文件清单与运行目录上下文路径）
    notifier.py                       # state.json 原子持久化、HALTED.md 生成、osascript 桌面通知
    schemas/
      gen_plan_prompt.schema.json     # GEN_PLAN_PROMPT 结构化输出 Schema
      review_plan.schema.json         # REVIEW_PLAN 结构化输出 Schema（含 expected_db_delta 等）
      gen_impl_prompt.schema.json     # GEN_IMPL_PROMPT 原子子目标数组 Schema
      verify_impl.schema.json         # VERIFY_IMPL 结构化输出 Schema
    settings/
      agy-autonomous-settings.json    # 与 ~/.gemini/antigravity-cli/settings.json 同源的会话权限配置模板（always-proceed + deny rm -rf）
docs/
  design/
    auto-pipeline.md                  # 本方案文档（第一阶段产物）
  process/
    review-checklist.md               # 审查规程全文（第二阶段编写）
    pipeline-queue.json               # 有序步骤与门禁队列（第 1 项为 gate-stage-2-retro，其后为 3.0..9.2 及各阶段 milestone）
    decisions.md                      # 用户拍板决定记录（初始含文件头与记录格式规范）
```

同时在第二阶段配置好本机 `~/.gemini/antigravity-cli/settings.json`（权限 `0600`，内容与第 2 节第 4 条一致），并用脚本自检确认 `rm -rf` 拒绝规则生效。

---

## 9. 试运行方案与正式运行启动门禁

### 9.1 第一次运行：以第 `3.0` 步为对象的只读试运行

框架代码在第二阶段实现并通过外部审查后，**第一次运行固定为试运行**：

- **启动命令**：`python3 scripts/auto-pipeline.py --dry-run-step 3.0`
- **执行路径（只走前 3 个状态即停止）**：
  1. `PREFLIGHT（只读模式）`：核对 8080 在线、`main == origin/main`、记录正式库全表快照，在临时只读工作树（不创建 `step-3.0` 分支，不向远端推送任何分支）准备只读上下文；
  2. `GEN_PLAN_PROMPT`：调用审查者（`claude-opus-5-5-high`）针对计划第 `3.0` 步（“阶段 3：链接与执行计划——本阶段测试用例设计与评审”）生成第一阶段方案提示词 `01-plan-prompt.md`（试运行提示词中显式声明：试运行不调 `req-cli.py` 写正式库需求表）；
  3. `DRAFT_PLAN`：调用实施者（`gemini-4-carbon-high`）阅读规范第五部分 1–3 节与现有代码，产出 `3.0` 的第一阶段方案 `02-plan-r1.md`；
  4. `REVIEW_PLAN`：调用审查者（`claude-opus-5-5-high`）对照规范与 `docs/process/review-checklist.md` 审查该方案，产出 `03-review-plan-r1.out.json` 与 `03-review-plan-r1.md`，**随即在此处正常终止**。
- **零副作用保证**：
  - 全部输入、输出、耗时、Token 用量与结构化审查结论均写入 `~/baton-runs/<时间戳>-dryrun-3.0/`；
  - 试运行结束后脚本机械断言：仓库 `git show-ref` 与启动前逐字相同、工作区零改动、无新分支或新提交、正式库 `baton` 包括 `requirement` 表在内的**全部表行数**与启动前逐字相同。
- **外部校准**：试运行产出的提示词、实施者方案、审查者结论交由用户转外部复核，用于校准审查者（`Claude Opus 5.5`）的尺度与审查规程；校准通过前不进入正式运行。

### 9.2 正式运行的前置门禁

1. `docs/process/pipeline-queue.json` 的**第一项**固定为：
   - `id`: `"gate-stage-2-retro"`
   - `kind`: `"USER_DECISION_GATE"`
   - `title`: `"阶段 2 里程碑复盘 C 部分结论定稿"`
2. 在阶段 2 复盘记录（`docs/milestones/stage-2.md` 第 4 节 C 部分）的各项结论由用户定下、写入仓库（含 `docs/process/decisions.md` 及必要的规范/计划修订）并合入 `main`、且将该队列首项标为 `RESOLVED` 之前，调度脚本拒绝开始阶段 3 的任何步骤（包括 `3.0` 的正式执行）。
