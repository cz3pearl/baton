# Baton 自动推进框架设计方案（`ops-auto`）

> 依据：`AGENTS.md`、当前实施计划（`docs/implementation-plan-v*.md`，由脚本机械唯一匹配）、`AGENTS.md` 第 5 节指定的规范文件（`docs/meta-logic-v*.md`，由脚本机械唯一匹配）、`docs/process/review-checklist.md`、`docs/process/decisions.md`
> 关联需求单：`REQ-20261216-001`
> 适用范围：按 `docs/process/pipeline-queue.json` 有序推进当前阶段计划步骤（启动前受 `gate-stage-2-retro` 用户决定门禁约束；每次排至当前阶段 `MILESTONE_GATE` 为止，里程碑复盘后再以单独提交续排下一阶段）

---

## 1. 目标、角色分工与核心原则

### 1.1 目标与三方分工

本框架通过仓库内受版本管理的本地调度脚本，驱动“方案 → 审查 → 实施 → 脚本全套验证 → 独立核验 → 修正循环 → 三段式合入”的闭环，按当前实施计划逐步推进。三方职责严格分离：

| 角色 | 载体 / 模型配置 | 职责范围 | 明确禁止 |
|---|---|---|---|
| **调度脚本** | `scripts/auto-pipeline.py` 及 `scripts/auto_pipeline/*`（Python 3 标准库，零第三方包） | 维护单实例运行锁；读取步骤队列；在步骤开始时按计划第八节第 1 条自动建单并在合入核对完成后回写 `COMPLETED`；在步骤开始时备份正式库只读快照 SQL；通过 `agy -p` 一次性无头调用各角色（统一设置 `BATON_AUTO_PIPELINE=1`、`PYTHONDONTWRITEBYTECODE=1`）；在每次调用前后执行白名单机械护栏（8080 进程守恒与遗留 Java 监听检查、Git 引用与工作区检查、受保护路径检查、正式库 `COUNT(*) + CHECKSUM TABLE` 整库快照比对、临时库残留核对）；在 `VERIFY_SUITE` 独立工作树亲自跑全套验证；按白名单校验结构化结论并汇总 `NON_BLOCKING` 观察；执行固定合入三段（快进合入推送、`start_new_session=True` 启动 `./bin/restart.sh`、基于脚本推导预期值的正式库与验证台只读核对）；命中停下条件时原子写状态文件并通过 `osascript` 发送本机桌面通知后停止 | **不做任何语义判断或自由文本猜测**；不设任何“认不出时默认放行”分支；不自行越过任何护栏失败或门禁；不自动变基或重建落后于 `main` 的分支；不使用 `rm -rf`；不修改全局 `~/.gemini/antigravity-cli/settings.json` |
| **审查者** | 主模型：`Claude Opus 5.5`（High，`--model claude-opus-5-5-high --effort high`）<br>额度耗尽备用模型：`Gemini 4 Carbon`（High，`--model gemini-4-carbon-high --effort high`） | 编写第一阶段方案提示词与第二阶段实施提示词；审查实施者方案；在 `VERIFY_IMPL` 独立只读工作树中读取 `VERIFY_SUITE` 全套验证日志并开展专项独立核验（逐提交/逐行审查、参考实现与 `/tmp` 独立脚本双算对照、反例有效性核查、对 `x.0` 用例设计步执行双向规范追溯）；按 `--json-schema` 输出带 `BLOCKING` / `NON_BLOCKING` 分级的结构化结论（`PASS` / `REVISE` / `ESCALATE_USER`，以及新增迁移步在临时库实测得到的 `declared_db_delta`）。当主模型命中额度耗尽白名单且现场满足安全重试条件时，由调度脚本自动回退至备用模型并在同进程内记忆直连（新进程/`--resume` 时重探主模型） | **不修改任何仓库文件，不提交，不推送，不建单或改单，不启停 8080 服务，不操作正式库写接口，不调用浏览器/MCP 工具操作正式服务，不允许“PASS 但附修改建议”** |
| **实施者** | `Gemini 4 Carbon`（High）<br>CLI 参数：`--model gemini-4-carbon-high --effort high` | 按提示词只读调研并产出第一阶段方案；在方案通过后于步骤专用工作树 `.worktrees/step-<slug>` 中按原子子目标实现、自测、逐个子目标单独提交并立即推送到步骤分支；在 `FIX_LOOP` 中针对 `VERIFY_SUITE` 失败日志或 `VERIFY_IMPL` 阻塞项追加新提交修复 | **不建单或改单，不启停 8080 服务，不触碰或合入 `main`，不推送 `main`，不改写已推送提交，不触碰受保护路径（除非队列 `allow_paths` 显式放行），不留存自启的临时 Java 监听进程，不触碰正式库写操作** |

### 1.2 核心运行原则

1. **每次调用从干净上下文开始**：每次 `agy -p` 调用均为全新独立会话（不传 `--continue` 或 `--conversation`）。跨调用连续性**只靠文件**：仓库内的受控文档（`AGENTS.md`、当前实施计划、`AGENTS.md` 第 5 节指定的规范文件、设计文档、审查规程 `docs/process/review-checklist.md`、决定记录 `docs/process/decisions.md`）以及仓库外运行目录中本步骤已落盘的提示词、方案、审查意见、脚本全套验证日志与核验报告。
2. **规范与计划文件机械唯一发现（不写死版本号，R16）**：方案、规程、提示词模板与代码中一律不写死带版本号的规范或计划文件名。脚本运行时按 `docs/meta-logic-v*.md` 与 `docs/implementation-plan-v*.md` 机械匹配，**必须恰好各匹配到 1 个文件**，否则立即按状态无法判断停下。
3. **护栏与解析一律白名单（R17）**：框架中的所有判断（环境与调用后护栏、受保护路径检查、结构化结论 Schema 与枚举校验、状态机阶段转移、队列条目类型与状态、断点续跑核对）只放行明确认得的合法状态；凡认不出的、缺字段的、多出未知键的、未列入白名单的，一律按第 7.2 节第 7 类立即停下，绝不设默认放行分支。
4. **合入前不等用户逐步确认（含 `x.0` 步，R8）**：依据 2026-12-16 用户决定，任何 `PLAN_STEP`（包括 `x.0` 测试用例设计步骤）在通过 `VERIFY_SUITE` 与 `VERIFY_IMPL(PASS)` 后直接进入合入三段，不设逐步确认门禁，也不提供 `--approve` 参数。用户的管理防线集中在阶段里程碑（`MILESTONE_GATE`）与后期产品验收；`x.0` 步的质量把关全部落在 `docs/process/review-checklist.md` 的“用例设计步骤（`x.0`）”专章与 `VERIFY_SUITE` 中的 casecheck 全量核对（覆盖矩阵 `0` 空格）上，两者缺一不可。
5. **框架本身不由内部审查者自审**：`ops-auto` 的方案、审查规程、`AGENTS.md` 修订及调度脚本实现，统一交由用户转外部审查确认后方可合入。

---

## 2. `agy` 命令行技术底座（基于本机 `v1.5.31` 实测与 P0–P6 补测结论）

1. **可执行文件、模型标识、推理强度锁定与审查者额度自动回退**：
   - 路径：`/Users/miao/.gemini/bin/agy`（实测版本 `1.5.31`）。
   - 审查者主模型：`REVIEWER_MODEL = "claude-opus-5-5-high"`，审查者额度耗尽备用模型：`REVIEWER_FALLBACK_MODEL = "gemini-4-carbon-high"`；实施者模型：`IMPLEMENTER_MODEL = "gemini-4-carbon-high"`（`--selftest` 第 `[1/10]` 项同时核对三项常量均在 `agy models` 输出中）。
   - 每次调用固定传入 `--model <*-high> --effort high --disable-slash-commands`，在 CLI 入口层双重锁定 `High` 推理强度并禁用打印模式下的斜杠命令/技能展开。
   - **退出码 `3` 白名单精确分类与主备自动回退**：实测 `agy` 在 `--print-timeout` 与 HTTP `429` 额度耗尽等错误下均可能返回退出码 `3`。`AgyRunner` 在子进程结束后先安全解析 `out_path` JSON 信封与 `err_path` 中的 `AGY_ERROR: {...}` JSON 行，严格按白名单区分：① **额度耗尽**（`AGY_ERROR` 含 `status == "RESOURCE_EXHAUSTED"` 或 `error_code == 429` 且 `short_error` 不分大小写含 `"third-party quota reached"`、`"third-party usage limit reached"` 或 `"quota"`；或 `out_path` `status == "ERROR"` 且 `error` 含 `"third-party quota reached"`、`"third-party usage limit reached"`，或同时含 `"resource_exhausted"` 与 `"quota"`。其中 `"third-party usage limit reached"` 是 `agy` 1.6.1 在 Opus 5 小时用量上限时的说法，2026-12-20 实测）；② **打印超时**（外层硬超时、`finished_reason == "print_timeout"`、`AGY_ERROR` `reason == "print_timeout"` / `status == "DEADLINE_EXCEEDED"`，或无明确非超时错误时的 `rc == 3`）；③ **其余失败**保留真实 `AGY_ERROR.short_error` / `envelope["error"]` / `stderr` 末行摘要。审查者主模型命中额度耗尽时，先校验 `can_retry_fn()`（不满足则立即抛第 7 类 `DIRTY_STATE_NO_RETRY`），满足则将主模型失败产物不覆盖归档为 `<prefix>.quota-primary[N].{out.json,err.log,meta.json}` 后自动切至 `gemini-4-carbon-high`（备选模型享有完整常规重试预算），并在同进程内记忆直连备选模型、在 `calls.jsonl` 记录真实 `model` 与 `fallback_from`；新进程或新 `--resume` 启动时集合为空，自动重探 `claude-opus-5-5-high`。
2. **子进程环境变量、输出捕获与 `--json-schema` 双重校验（P1、R7、R9）**：
   - 所有子进程（含 `agy`、`git`、`mvn`、`mysql`、`mysqldump`、`casecheck.py`、`./bin/restart.sh`）统一注入环境变量 `BATON_AUTO_PIPELINE=1` 与 `PYTHONDONTWRITEBYTECODE=1`（P5 实测 `.worktrees/` 由 `.git/info/exclude` 忽略，配合 `PYTHONDONTWRITEBYTECODE=1` 确保工作树不产生 `.pyc` 杂物）。
   - Python `subprocess` 以 `stdin=subprocess.DEVNULL` 启动 `agy -p`，将 `stdout` 与 `stderr` 重定向至运行目录文件，统一开启 `--output-format json`。
   - P1 补测证实：`claude-opus-5-5-high` 与 `gemini-4-carbon-high` 均原生支持 `--json-schema <schema_file>`，CLI 会在单行 JSON 信封中输出解析后的 `structured_output` 对象；若 Schema 文件本身 JSON 语法错误，CLI 直接以退出码 `1` 拒绝启动并在 `stderr` 报 `Error: invalid --json-schema`。
   - **双重校验（R9、R17）**：除向 CLI 传 `--json-schema <schema_file>` 外，脚本收到 `structured_output` 后必须再用自带的标准库白名单校验器复核一遍（校验对象类型、必填键齐全、无未声明多余键、字段类型与枚举值完全匹配），并检查结论是否自相矛盾（如 `verdict == "PASS"` 却含 `BLOCKING` 发现，或 `verdict == "REVISE"` 却无 `BLOCKING` 发现），任何不符或矛盾一律按第 7.2 节第 7 类停下。脚本不对生成的提示词做禁用词文字扫描——模型有没有私自建单、有没有启停服务一律不看文字而**由行为护栏把关**（调用前后正式库整库快照含 `requirement` 表完全不变、`8080` 监听进程号不变）。
3. **不碰全局配置，按文件路径传入会话权限模板并逐条拦截 `rm` 递归删除变体（P2、P4、R10）**：
   - **严禁创建或修改全局 `~/.gemini/antigravity-cli/settings.json`**（P2 补测前后均确认该文件不存在）。
   - P2 补测证实：`--settings <file_path>` 支持直接传文件路径，但严格校验顶级键名——包含 `"$schema"` 元数据键会报 `Error: --settings: unknown setting "$schema"`（退出码 `1`）；且原正则规则无法拦截分开写的 `rm -r -f` 与大写 `rm -Rf`，而改为显式逐条枚举前缀规则后，`echo ok` 正常自动执行，`rm -rf`、`rm -fr`、`rm -r -f`、`rm -Rf` 四种变体全部在工具层被硬拦截（`Matches user-configured deny rule`）；P4 补测进一步证实无头实施者在该配置下可在步骤工作树正常完成新建文件、`git commit` 与 `git push`。
   - 因此每次调用固定传 `--settings <repo>/scripts/auto_pipeline/settings/agy-autonomous-settings.json`，模板内容不含 `"$schema"`，如下：
     ```json
     {
       "agentMode": "accept-edits",
       "toolPermission": "always-proceed",
       "artifactReviewPolicy": "always-proceed",
       "enableTerminalSandbox": false,
       "allowNonWorkspaceAccess": true,
       "permissions": {
         "deny": [
           "command(rm -rf)",
           "command(rm -fr)",
           "command(rm -Rf)",
           "command(rm -fR)",
           "command(rm -rF)",
           "command(rm -Fr)",
           "command(rm -RF)",
           "command(rm -FR)",
           "command(rm -r -f)",
           "command(rm -f -r)",
           "command(rm -R -f)",
           "command(rm -f -R)",
           "command(rm -r -F)",
           "command(rm -F -r)",
           "command(rm -R -F)",
           "command(rm -F -R)",
           "command(rm -r)",
           "command(rm -R)",
           "command(rm --recursive)",
           "command(rm -f --recursive)",
           "command(rm --force --recursive)",
           "command(rm --recursive -f)",
           "command(rm --recursive --force)"
         ]
       }
     }
     ```
4. **工作区钩子开关与 MCP 工具边界（P3、R15）**：
   - P3 补测证实：无头调用 `agy -p` 时，工作区 `.agents/hooks.json` 中的 `PreInvocation` 钩子 `.agents/hooks/remind_requirement.py` **会生效执行**（更新 `/tmp/baton-req-hook-state.json` 并注入 `system_message`），且调度器设置的环境变量 `BATON_AUTO_PIPELINE=1` **能原样传入钩子子进程**。由于 R1 已规定自动推进中需求单统一由调度脚本建单和回写、模型不建单不改单，因此在 `remind_requirement.py` 开头增加判断：当 `os.environ.get("BATON_AUTO_PIPELINE") == "1"` 时直接输出 `{}` 并退出（不写状态文件、不注入需求登记提醒）；交互会话无此环境变量，行为保持不变。
   - P3 补测同时证实：无头调用会读取 `~/.gemini/config/mcp_config.json` 中的懒加载 MCP 服务器列表（`baton-demo-browser`、`baton-prod-viewer`、`chrome-devtools`）。因此在所有自动化提示词中明确禁止调用任何浏览器或 MCP 工具，同时每次调用前后的正式库 `COUNT(*) + CHECKSUM TABLE` 整库快照护栏确保对 `8080` 的任何写副作用都会被立即拦截。
5. **远端分支保护现状（P6）**：
   - 本机未安装 `gh` CLI（`gh` 不可用）。主分支 `main` 的防篡改完全由本框架在本地每次调用前后的 `main == origin/main == base_main_sha` 锚定核对、受保护路径检查及只由脚本在 `MERGE_STAGE_1` 执行 `git merge --ff-only` 机械保障。

---

## 3. 步骤队列与单步骤状态机

### 3.1 步骤队列与门禁类型（`docs/process/pipeline-queue.json`，R13、R17）

队列仅允许以下三种白名单 `kind`（出现未知 `kind` 或未知 `status` 立即按第 7.2 节第 7 类停下），且每次只排到当前阶段的 `MILESTONE_GATE` 为止（阶段 2 收尾至阶段 4 含前置阶段 P 已完成至 `milestone-4`［`RESOLVED`］，当前已续排阶段 5：`5.0` → `5.1` → `5.2` → `5.3` → `5.4` → `5.5` → `5.6` → `5.7` → `5.8` → `5.9` → `milestone-5`［`OPEN`］；里程碑复盘结束后再以单独提交续排下一阶段）：

1. **`USER_DECISION_GATE`（用户决定门禁）**：
   - `status` 只允许 `"OPEN"` 或 `"RESOLVED"`。
   - 队列第 1 项固定为 `gate-stage-2-retro`（初始 `"OPEN"`）。尽管阶段 2 复盘结论已写入并合入 `main`，但在本自动推进框架本身经外部审查合入 `main` 后，才由用户或交互会话将其标为 `"RESOLVED"`，防止框架未经审查通过即正式开跑。未标为 `"RESOLVED"` 时，`--run` 启动即停下并通知用户。
2. **`PLAN_STEP`（计划步骤）**：
   - 如 `2.11`、`3.0`～`3.4`、`P.1a`～`P.3`、`4.0`～`4.6`、`5.0`～`5.9`，可选配字符串数组 `allow_paths`（仅可放行第 5.3 节规定的用例与核对脚本路径，绝不可放行规范、计划、`AGENTS.md` 或框架自身）。
   - 所有 `PLAN_STEP`（含 `x.0` 用例设计步）均走完整状态机并在核验通过后直接合入，不等用户逐步确认（R8）。
3. **`MILESTONE_GATE`（阶段里程碑门禁）**：
   - `status` 只允许 `"OPEN"` 或 `"RESOLVED"`。已完成的阶段里程碑（如 `milestone-3`、`milestone-4`，见 `docs/milestones/stage-3.md`、`docs/milestones/stage-4.md`）置为 `"RESOLVED"`；当前队列末尾为 `milestone-5`（`"OPEN"`），推进到此处时脚本自动停下并通知用户开展阶段 5 里程碑验证与复盘。

### 3.2 单步骤状态流转图

```mermaid
stateDiagram-v2
    [*] --> PREFLIGHT
    PREFLIGHT --> GEN_PLAN_PROMPT: 门禁放行 & 8080在线 & main==origin/main & mysqldump备份与建单完成 & 基线快照完成
    PREFLIGHT --> HALTED_FOR_USER: 命中门禁 / 环境护栏失败 / 计划行提取非唯一

    GEN_PLAN_PROMPT --> DRAFT_PLAN: verdict=READY (仓库与正式库零改动 & 8080进程守恒)
    GEN_PLAN_PROMPT --> HALTED_FOR_USER: verdict=ESCALATE_USER / 护栏或重试失败

    DRAFT_PLAN --> REVIEW_PLAN: 产出方案 & 零代码提交 & 正式库零改动 & main未动
    DRAFT_PLAN --> HALTED_FOR_USER: 护栏或重试失败

    REVIEW_PLAN --> GEN_IMPL_PROMPT: verdict=PASS 且无BLOCKING (正常模式)
    REVIEW_PLAN --> DRY_RUN_DONE: --dry-run-step 试运行完成截断
    REVIEW_PLAN --> DRAFT_PLAN: verdict=REVISE(含BLOCKING) 且 plan_fix_round < 3
    REVIEW_PLAN --> HALTED_FOR_USER: verdict=ESCALATE_USER / 结论自相矛盾 / plan_fix_round >= 3 / 护栏失败

    GEN_IMPL_PROMPT --> IMPLEMENT: 产出有序原子子目标列表 subgoals[1..m]
    GEN_IMPL_PROMPT --> HALTED_FOR_USER: 护栏或重试失败

    IMPLEMENT --> IMPLEMENT: 当前子目标通过4项提交检查、受保护路径检查、正式库快照与8080检查，推进下一子目标
    IMPLEMENT --> VERIFY_SUITE: 全部子目标完成 & main未动
    IMPLEMENT --> HALTED_FOR_USER: 任一护栏失败 / 触碰受保护路径 / 推送或调用重试后仍失败

    VERIFY_SUITE --> VERIFY_IMPL: 脚本在 .worktrees/suite-<slug> 跑通 check.sh + 临时MySQL + casecheck 全量核对 + 交付说明核对
    VERIFY_SUITE --> FIX_LOOP: 全套验证未通过 且 impl_fix_round < 2 (带失败日志进入修正，计入修正轮数)
    VERIFY_SUITE --> HALTED_FOR_USER: 全套验证未通过且 impl_fix_round >= 2 / 环境或正式库护栏异常

    VERIFY_IMPL --> MERGE_STAGE_1: verdict=PASS 且无BLOCKING & verified_sha==suite_sha==origin/step-<slug>
    VERIFY_IMPL --> FIX_LOOP: verdict=REVISE(含BLOCKING) 且 impl_fix_round < 2
    VERIFY_IMPL --> HALTED_FOR_USER: verdict=ESCALATE_USER / 结论矛盾 / 新增迁移缺declared_db_delta / impl_fix_round >= 2 / 护栏失败

    FIX_LOOP --> VERIFY_SUITE: 实施者追加修正提交并推送 & 4项提交检查与受保护路径检查通过 (impl_fix_round += 1)
    FIX_LOOP --> HALTED_FOR_USER: 任一护栏失败 / 重试仍失败

    MERGE_STAGE_1 --> MERGE_STAGE_2: 记录 pre_restart_pid 与基线快照 & main 快进合入推送成功 & 逐项核对远端/工作树/本地分支已清空
    MERGE_STAGE_1 --> HALTED_FOR_USER: 非快进 / verified_sha!=suite_sha / 推送重试后仍失败 / 清理核对残留

    MERGE_STAGE_2 --> MERGE_STAGE_3: 读取 state.json 的 pre_restart_pid & start_new_session 启动 ./bin/restart.sh 成功 & 唯一新进程监听 8080
    MERGE_STAGE_2 --> HALTED_FOR_USER: 缺 pre_restart_pid / 重启或正式库迁移失败（立即停下，不修复不改库）

    MERGE_STAGE_3 --> NEXT_STEP: 校验 08-pre-restart-db.json 存在 & 核对正式库、Flyway、只读接口、验证台根节点全部一致 & 回写需求单 COMPLETED & 追加 completed-steps.jsonl
    MERGE_STAGE_3 --> HALTED_FOR_USER: 缺基线文件或任一核对项不一致

    NEXT_STEP --> [*]
```

### 3.3 各状态转移明细表（输入、输出、成功条件、失败处理）

下表中 `<step_dir>` 指仓库外运行目录 `~/baton-runs/<run_id>/steps/<step_slug>/`。
- **casecheck 全量核对**固定为完整命令：
  `python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types`
- **每次模型调用前**，脚本均先执行 `ensure_8080_before_call()`：用 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 检查 `8080`；若未监听则以 `start_new_session=True` 执行 `./bin/restart.sh`，确认唯一 Java 进程监听 `8080` 且 `GET /api/health` 返回 `200`，记下 `pid_8080` 与正式库整库快照（`COUNT(*) + CHECKSUM TABLE + flyway_schema_history` 最后一行）。
- **每次模型调用后**，脚本统一核对：① `8080` 仍由同一个 `pid_8080` 监听，且全机无除 `pid_8080` 以外的任何遗留 Java TCP 监听进程（R6）；② 正式库整库快照（含 `requirement` 表在内的全部表 `COUNT(*)`、`CHECKSUM TABLE` 及 `flyway_schema_history` 最后一行）与调用前**逐字完全相同**（R4）；③ `SHOW DATABASES LIKE 'baton_check_%'` 为空。

| 阶段状态 | 执行方 | 输入文件 | 输出文件（位于 `<step_dir>/`） | 成功条件（全部由脚本按白名单机械判定） | 失败处理 |
|---|---|---|---|---|---|
| **`0. PREFLIGHT`** | 脚本 | `docs/process/pipeline-queue.json`、`~/baton-runs/completed-steps.jsonl`、当前实施计划与规范文件、主工作区 Git 状态、正式库 `baton` | `00-preflight.json`<br>`00-prod-backup.sql`（正式模式） | 0. **跨运行完成台账前置核查（正式模式）**：读取 `~/baton-runs/completed-steps.jsonl`（任何行 JSON 解析失败、缺字段或含未知字段立即按第 7 类判停）；若台账已记录当前 `step_id`，核验其 `merged_sha` 是否为 `origin/main` 的祖先——是祖先则直接跳过本步（写日志、不建单），不是祖先则按第 7 类立即判停；<br>1. 当前队列项为 `PLAN_STEP`；按 `docs/meta-logic-v*.md` 与 `docs/implementation-plan-v*.md` 机械匹配均恰好各 1 个文件（R16）；从计划文件按 `\| <step_id> \|` 机械提取本步行原文恰好 1 行（提取出本步行原文、规范章节、用例组）；<br>2. `8080` 唯一 Java 进程监听且 `GET /api/health` 返回 `200`，无其他遗留 Java 监听进程；<br>3. 主工作区在 `main` 分支、`git status --porcelain` 为空、`git fetch origin` 后 `main == origin/main`（记为 `base_main_sha`）；无 `baton_check_%` 临时库；**正式模式下远端不存在本步的 `origin/step-<slug>` 分支**（若已存在则按第 7 类 `STEP_REMOTE_BRANCH_EXISTS` 停下，提示先清理残留，不自动清理；本地分支和工作树按现有规则处理）；<br>4. **正式模式（非 `--dry-run-step`）**：① 用 `mysqldump --single-transaction baton` 只读备份正式库到 `00-prod-backup.sql`（R4，仅供事后恢复参考，脚本绝不自动恢复）；② 由脚本调用 `req-cli.py create` + `update --status IN_PROGRESS` 建单（R1：原话固定为 `"实现 Baton 计划第 <x.y> 步"` 附计划表格该行原文、对应规范章节、用例组，`--conversation-id` 为 `auto-<run_id>-<step_id>`；断点续跑已有 `req_code` 时不重复建单）；③ 建单完成后采集正式库整库基线快照写入 `00-preflight.json`；④ 创建/重置 `.worktrees/review-ro`（detached at `base_main_sha`）与 `.worktrees/step-<slug>`（分支 `step-<slug>` at `base_main_sha`）。<br>**试运行模式（`--dry-run-step`）**：不备份、**不建需求单**（R1）、不建 `step-<slug>` 分支，仅建只读分离头工作树并记录整库基线快照 | 任一不满足 → 写 `state.json`（`HALTED_FOR_USER`）与 `HALTED.md`，`osascript` 通知用户并退出 |
| **`1. GEN_PLAN_PROMPT`**<br>生成方案提示 | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-ro`） | 第 4.1 节审查者必读清单、`00-preflight.json`（含计划行原文、规范章节、用例组） | `01-gen-plan-prompt.in.md`<br>`01-gen-plan-prompt.out.json`<br>`01-plan-prompt.md` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. `structured_output` 经脚本白名单校验通过：`verdict == "READY"`，`needs_spec_change == false`，`needs_product_decision == false`，`plan_prompt_markdown` 非空（硬性红线由实施模板统一注入，脚本不做提示词禁用词文字检查，改由行为护栏把关）；<br>3. 调用后只读护栏：`git for-each-ref refs/heads refs/tags` 与 `git ls-remote --heads origin` 无变化（R7，不比对 `refs/remotes`）、主工作区与 `review-ro` 的 `git status --porcelain` 为空、正式库整库快照零变化、`8080` PID 未变且无遗留 Java 监听进程、无 `baton_check_%` 库 | 模型调用失败（工作树未脏且正式库未变）→ 等 `10s` 重试 1 次；仍失败、`verdict == "ESCALATE_USER"` 或护栏不符 → 停下并通知用户 |
| **`2. DRAFT_PLAN`**<br>实施者出方案（文件轮次 `k=1,2,…` 由已有 `02-plan-r*.md` 最大编号 `+1` 机械推出） | 实施者<br>（`gemini-4-carbon-high`，正式模式 `cwd=.worktrees/step-<slug>`；试运行 `cwd=.worktrees/dryrun-ro`） | 第 4.1 节实施者必读清单、`01-plan-prompt.md`（只要步骤目录已有 `03-review-plan-r*.md`，就附上编号最大的那份；提示词明确要求 `docs/process/decisions.md` 中针对本步的决定必须照办）。第 `k ≥ 2` 版起还附上上一版方案 `02-plan-r<k-1>.md` 的路径，要求在上一版上修订：只改审查意见（或上报原因）要求的地方及必须连带修改的地方，其余原样保留；开头写“本版改动清单”，逐条对应审查意见；输出仍是完整方案（`DEC-20261221-01`）。方案引用仓库文件时写路径加类名、方法名、字段名或章节标题，不写行号或带行号的链接（`DEC-20261221-03`） | `02-draft-plan-r<k>.in.md`<br>`02-draft-plan-r<k>.out.json`<br>`02-plan-r<k>.md`（任何已有文件都不覆盖） | 1. `agy` 退出码 `0`，`status == "SUCCESS"`，`response` 非空且含“与提示不一致之处”（或“与方案不一致之处”）小节；<br>2. 第一阶段零改动护栏：`git fetch origin` 后 `main == origin/main == base_main_sha`，`git for-each-ref refs/heads refs/tags` 与 `git ls-remote --heads origin` 无变化；主工作区与当前工作树 `git status --porcelain` 为空且 `HEAD == base_main_sha`；<br>3. 正式库整库快照（含 `requirement` 表）与调用前**完全相同**（R1、R4）；`8080` PID 未变且无遗留 Java 监听进程；无 `baton_check_%` 库 | 模型调用失败且现场干净 → 等 `10s` 重试 1 次；仍失败或护栏不符 → 停下并通知用户 |
| **`3. REVIEW_PLAN`**<br>审查方案（同号轮次 `k`） | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-ro`） | 第 4.1 节审查者必读清单、`01-plan-prompt.md`、`02-plan-r<k>.md`（提示词明确要求违反 `docs/process/decisions.md` 中针对本步决定的判为阻塞项）。第 `k ≥ 2` 轮起还附上上一版方案 `02-plan-r<k-1>.md` 与上一轮审查意见 `03-review-plan-r<k-1>.md`（缺任何一份即按第 7 类 `REVIEW_PLAN_MISSING_PREVIOUS` 停下），复审先做三项：逐条核对上轮阻塞项是否落实（单列“上轮阻塞项落实情况”）；用 `diff -u` 对照两版，清单外的改动或改坏原本正确的内容判阻塞；再照常全面审查整份方案（`DEC-20261221-01`）。方案引用仓库文件出现行号或带行号的链接的判阻塞，“本版改动清单”引述被删去的旧写法除外；核对引用只核对所引文件、符号或章节存在且与描述相符（`DEC-20261221-03`） | `03-review-plan-r<k>.in.md`<br>`03-review-plan-r<k>.out.json`<br>`03-review-plan-r<k>.md`（任何已有文件都不覆盖） | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；调用后只读护栏全部通过（同阶段 1）；<br>2. `structured_output` 通过白名单与自洽性校验（R3、R9、R12：不含 `expected_db_delta` 等预测字段；每条 `findings` 必带 `severity` ∈ `{"BLOCKING","NON_BLOCKING"}`；`PASS` 时不得有任何 `BLOCKING`，`REVISE` 时必须至少有 1 条 `BLOCKING`）；脚本将 `NON_BLOCKING` 条目追加汇总至 `<run_dir>/observations.md`；<br>3. 若为 `--dry-run-step` 试运行模式：校验通过并落盘后直接进入 `DRY_RUN_DONE` 正常退出；<br>4. 正式模式下：`needs_spec_change == false`、`needs_product_decision == false` 且 `verdict == "PASS"` | • `verdict == "REVISE"` 且 `plan_fix_round < 3`：`plan_fix_round += 1`（`plan_fix_round` 只统计判返工次数，不受上报续跑影响），回转 `DRAFT_PLAN`；<br>• `plan_fix_round >= 3`、`verdict == "ESCALATE_USER"`、结论自相矛盾、`needs_spec_change` 或 `needs_product_decision` 为真、或重试仍失败 → 停下并通知用户 |
| **`4. GEN_IMPL_PROMPT`**<br>生成实施提示 | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-ro`） | 第 4.1 节审查者必读清单、通过的 `02-plan-r<p>.md`、`03-review-plan-r<p>.md` | `04-gen-impl-prompt.in.md`<br>`04-gen-impl-prompt.out.json`<br>`04-impl-subgoals.json`<br>`04-impl-subgoal-<s>.md` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. `structured_output` 通过白名单校验：`verdict == "READY"`，`subgoals` 为非空有序数组（每个需独立提交并推送的原子子目标占 1 项；硬性红线由实施模板统一注入，子目标提示词只写本子目标要做的事，由行为护栏把关是否建单或启停服务）；<br>3. 调用后只读护栏全部通过 | 模型调用失败 → 等 `10s` 重试 1 次；仍失败、`ESCALATE_USER` 或护栏不符 → 停下并通知用户 |
| **`5. IMPLEMENT`**<br>实施各原子子目标（`s=1..m`） | 实施者<br>（`gemini-4-carbon-high`，`cwd=.worktrees/step-<slug>`） | 第 4.1 节实施者必读清单、`02-plan-r<p>.md`、`03-review-plan-r<p>.md`、`04-impl-subgoal-<s>.md` | `05-impl-s<s>.in.md`<br>`05-impl-s<s>.out.json`<br>`05-impl-s<s>.report.md`<br>`05-impl-s<s>.guard.json` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`，回报含“与方案不一致之处”小节；<br>2. **`main` 未动护栏（R14）**：`git fetch origin` 后 `main == origin/main == base_main_sha`，主工作区干净；<br>3. **四项提交与推送核对**：① `step-<slug>` 工作区 `git status --porcelain` 为空；② 本地 `HEAD == origin/step-<slug>`；③ 相对本轮前锚点新增提交**恰好 1 个**且提交标题含 `<step_id>`；④ 本轮前锚点（首轮为 `base_main_sha`）是新 `HEAD` 的祖先；<br>4. **受保护路径白名单核对（R5、R17）**：`git -c core.quotePath=false diff --name-status -M -z base_main_sha..HEAD` 按 NUL 解析（不认识的状态码或结构不完整一律按第 7 类判停），未触碰任何不可放行路径，也未触碰未在队列 `allow_paths` 声明的受保护用例/工具路径；<br>5. 正式库整库快照零变化；`8080` PID 未变且无遗留 Java 监听进程；无 `baton_check_%` 库 | • 调用失败且 `step-<slug>` 工作区干净、无未推送提交、正式库未变 → 等 `10s` 重试 1 次；<br>• 工作树已脏、提交数非 1、未推送、改写历史、`origin/main` 已前进、触碰受保护路径或任何护栏不符 → 保留现场，立即停下并通知用户 |
| **`5b. VERIFY_SUITE`**<br>脚本跑全套验证（轮次 `r=0..2`，R2） | 脚本<br>（`cwd=.worktrees/suite-<slug>`） | `origin/step-<slug>`（记为 `suite_sha`） | `05b-suite-r<r>.json`<br>`05b-suite-r<r>-check.log`<br>`05b-suite-r<r>-mysql.log`<br>`05b-suite-r<r>-casecheck.log` | 脚本 `git fetch origin --prune` 后在独立分离头工作树 `.worktrees/suite-<slug>` 检出 `origin/step-<slug>`（`suite_sha`），亲自依次运行：<br>1. `./bin/check.sh`：退出码 `0`，且解析两段 Surefire 汇总行均满足 `Tests run > 0`、`Failures == 0`、`Errors == 0`；<br>2. 临时库 `baton_check_auto_<slug_u>` 上的 `@Tag("mysql")` 测试（建库 → `mvn -f server/pom.xml test -Dgroups=mysql -Dsurefire.excludedGroups=ui-smoke -Dbaton.mysql.test.url=...` → `finally` 删库 → `SHOW DATABASES LIKE 'baton_check_%'` 确认为空）：退出码 `0`，且解析 Surefire 汇总行满足 `Tests run > 0`、`Failures == 0`、`Errors == 0`；<br>3. casecheck 全量核对完整命令：退出码 `0` 且末行为“全部通过”；<br>4. 本步交付说明 `docs/delivery/<步骤>.json`（格式见 `docs/design/build-progress.md`）：必须是工作树内的普通文件（本身与上级目录都不是指向工作树外的链接），不超过 256 KiB，UTF-8，无重复键的 JSON 对象，`format == "baton-delivery/1"` 且 `step` 等于本步编号；其余内容由该格式自带的 `mvn test` 完整核对；<br>5. 跑完后 `.worktrees/suite-<slug>` 的 `git status --porcelain` 为空、正式库整库快照零变化、`8080` PID 未变且无遗留 Java 监听进程 | • 若上述 1～4 任一测试/核对未通过，且环境护栏（正式库未变、无残留临时库）完好：若 `impl_fix_round < 2`，脚本用失败日志生成单个修正子目标直接转入 `FIX_LOOP`（计入修正轮数）；若 `impl_fix_round >= 2`，立即停下并通知用户；<br>• 若正式库变化、临时库删库失败或状态无法判断 → 立即停下并通知用户 |
| **`6. VERIFY_IMPL`**<br>审查者独立核验（轮次 `r=0..2`） | 审查者<br>（`claude-opus-5-5-high`，`cwd=.worktrees/review-verify`） | 第 4.1 节审查者必读清单、`02-plan-r<p>.md`、`03-review-plan-r<p>.md`、`05-impl-*.report.md`、`05b-suite-r<r>.*`（及历史 `06-verify-*`、`07-fix-*`）、检出 `suite_sha` 的 `.worktrees/review-verify` | `06-verify-r<r>.in.md`<br>`06-verify-r<r>.out.json`<br>`06-verify-r<r>.md`<br>`06-verify-r<r>.guard.json` | 1. `agy` 退出码 `0`，`status == "SUCCESS"`；<br>2. **独立核验只读护栏（R7）**：调用前后 `git for-each-ref refs/heads refs/tags` 与 `git ls-remote --heads origin` 零变化；主工作区、`step-<slug>`、`suite-<slug>`、`review-verify` 的 `git status --porcelain` 均为空；正式库整库快照零变化；`8080` PID 未变且无遗留 Java 监听进程；无 `baton_check_%` 库；<br>3. `structured_output` 通过白名单与自洽性校验（R9、R12），`NON_BLOCKING` 汇总写入 `<run_dir>/observations.md`；若 `base_main_sha..suite_sha` 新增了 `server/src/main/resources/db/migration/V*.sql` 迁移文件且 `verdict == "PASS"`，则必须给出在临时库实测得到的 `declared_db_delta`（缺项即判停，R3）；<br>4. `needs_spec_change == false`、`needs_product_decision == false`、`verdict == "PASS"`（无任何 `BLOCKING`），且记下 `verified_sha = suite_sha == origin/step-<slug>` | • `verdict == "REVISE"` 且 `impl_fix_round < 2`：按 `fix_subgoals` 转入 `FIX_LOOP`；<br>• `verdict == "REVISE"` 且 `impl_fix_round >= 2`：立即停下并通知用户；<br>• `ESCALATE_USER` / 结论矛盾 / 新增迁移缺 `declared_db_delta` / 护栏或重试失败 → 停下并通知用户 |
| **`7. FIX_LOOP`**<br>修正提交（`r=1..2`） | 实施者<br>（`gemini-4-carbon-high`，`cwd=.worktrees/step-<slug>`） | 第 4.1 节实施者必读清单、`02-plan-r<p>.md`、触发本轮修正的 `05b-suite-r<r-1>` 失败日志或 `06-verify-r<r-1>.md` 及 `fix_subgoals` | `07-fix-r<r>-s<s>.in.md`<br>`07-fix-r<r>-s<s>.out.json`<br>`07-fix-r<r>-s<s>.report.md`<br>`07-fix-r<r>-s<s>.guard.json` | 与阶段 `5. IMPLEMENT` 的 5 项机械成功条件完全相同（每个修正子目标必须作为**全新提交**追加在原 `origin/step-<slug>` 之上并立即推送，严禁 `amend` 或 `push --force`，严禁触碰受保护路径）；本轮全部修正子目标完成后 `impl_fix_round += 1` 并**转入 `VERIFY_SUITE`**（R2） | 与阶段 `5. IMPLEMENT` 相同：失败且现场干净仅重试 1 次，任何护栏不符立即停下并通知用户 |
| **`8①. MERGE_STAGE_1`**<br>快进合入与清理 | 脚本 | 主工作区、`origin/step-<slug>`、`suite_sha`、`verified_sha` | `08-merge-stage1.log`<br>`08-pre-restart-db.json`<br>更新 `state.json`（`pre_restart_pid`） | 1. 将重启前的 `8080` 进程号写入 `state.json`（`pre_restart_pid`），并记录重启前正式库整库快照 `08-pre-restart-db.json`；<br>2. `git fetch origin` 后确认：`main == origin/main == base_main_sha`，且 **`verified_sha == suite_sha == origin/step-<slug>`**（R2），并再次用 `-z` 核对受保护路径；<br>3. 在主工作区执行 `git merge --ff-only origin/step-<slug>` 成功；<br>4. 执行 `git push origin main` 成功（确认 `main == origin/main == verified_sha`）；<br>5. 删除远端 `step-<slug>` 分支、移除 `.worktrees/step-<slug>`、`.worktrees/suite-<slug>`、`.worktrees/review-verify` 及本地 `step-<slug>` 分支，随后逐项核对返回码及清理结果：`git ls-remote --heads origin step-<slug>` 为空、`git worktree list --porcelain` 不再含上述三个工作树、`git branch --list step-<slug>` 为空 | 非快进或 `verified_sha != suite_sha` 直接停下（绝不 merge commit 或 rebase）；`git push` 失败按 `25s` 间隔重试最多 `5` 次，仍失败（第 5 类）或任一清理核对项不符（第 4 类）立即停下并通知用户 |
| **`8②. MERGE_STAGE_2`**<br>重启正式服务 | 脚本 | `state.json`（`pre_restart_pid`）、`./bin/restart.sh`（`start_new_session=True`，R6） | `08-merge-stage2.log` | 1. 一律从 `state.json` 读取 `pre_restart_pid`（缺失或非法立即按第 7 类判停，绝不跳过进程号更新核对）；<br>2. 以 `start_new_session=True` 执行 `./bin/restart.sh` 退出码 `0`；<br>3. 当次 `ps` 与 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 确认**恰好 1 个** `baton-0.0.1-SNAPSHOT.jar` 进程在线且监听 `8080`（新 PID 必须与 `pre_restart_pid` 不同，且全机无其他遗留 Java 监听进程） | **缺少 `pre_restart_pid`（第 7 类）、迁移或重启失败（第 4 类）立即停下并通知用户，绝不尝试修复，绝不手工改库** |
| **`8③. MERGE_STAGE_3`**<br>正式库与服务只读核对、需求单闭环及台账追加（R1、R3、DEC-20261217-01） | 脚本 | 正式库 `baton`、`08-pre-restart-db.json`、合入后的 `main`、可选 `declared_db_delta`、本步 `req_code` | `08-merge-stage3.json`<br>追加 `~/baton-runs/completed-steps.jsonl` | **核对期间全程不调任何业务写接口**：<br>0. 读取 `08-pre-restart-db.json`（读不到或解析失败立即按第 7 类判停，绝不现场重新采集充当基线）；<br>1. **脚本双口径机械推导预期值（R3、DEC-20261217-01）**：① 在合入后的 `main` 上运行 casecheck 全量核对通过，解析出全仓预期用例总数 `derived_casecheck_total`；② 通过 Java 调用 `DefaultCapabilities.registry().registeredCaseGroups()` 取得当前已注册用例组列表，按白名单累加对应 `server/src/test/resources/lang/<group>.json` 用例数得到验证台预期已注册总数 `derived_registered_total`，并断言 `0 < derived_registered_total <= derived_casecheck_total`（支持 `x.0` 新增未注册用例过渡期）；③ 扫描 `server/src/main/resources/db/migration/V*__*.sql` 取最大 `V` 号作为 `derived_flyway_version`；<br>2. **正式库与迁移核对**：`flyway_schema_history` 最后一条版本等于 `derived_flyway_version` 且 `success == 1`；若本步无新增迁移文件（按 `-z` 零字节分隔检测），则重启后全部表的 `COUNT(*)` 与 `CHECKSUM TABLE` 与 `08-pre-restart-db.json` **完全相同**；若本步有新增迁移文件，则既有未声明变更表的 `COUNT(*)` 与 `CHECKSUM TABLE` 不变，新增/变更表行数与 `VERIFY_IMPL` 给出的 `declared_db_delta` 逐项一致；<br>3. **固定只读接口核对**：`GET /api/health` 返回 `200`；`GET /api/workbench/tree` 返回 `200` 且根节点 `totalCases == derived_registered_total`；<br>4. **验证台根节点运行核对**：调用 `POST /api/workbench/run {"nodeId":"root"}`（跑在临时 H2 上）返回 `200`，`failedCases == 0` 且 `passedCases == totalCases == derived_registered_total`；<br>5. **运行后复核正式库**：再次采集正式库整库快照（`COUNT(*) + CHECKSUM TABLE + flyway_schema_history` 最后一行），必须与第 2 步重启后快照**逐字完全相同**；<br>6. **需求单闭环回写（R1）**：上述只读核对全部通过后，由脚本调用 `python3 scripts/req-cli.py update --code <req_code> --status COMPLETED --delivery "<步骤号与合入提交哈希>"` 完成闭环；<br>7. **追加跨运行完成台账**：以“写临时文件、`fsync`、只追加”方式向 `~/baton-runs/completed-steps.jsonl` 追加一行（`step_id`、`merged_sha`、`run_id`、`req_code`、`completed_at`） | 缺少 `08-pre-restart-db.json` 或第 1～7 项任一失败/不符 → 立即停下并通知用户（不自动回滚或改库） |
| **`9. NEXT_STEP`** | 脚本 | `docs/process/pipeline-queue.json`、`state.json` | 更新 `state.json` | 将本步骤记为 `COMPLETED`，推进至队列下一项（若是 `--step <id>` 单步模式则在此正常结束）；若下一项为 `MILESTONE_GATE` 或 `USER_DECISION_GATE`（且 `status == "OPEN"`）则停下并通知用户 | 队列文件异常或出现未知条目类型 → 按白名单规则停下并通知用户 |

---

## 4. 两个角色每次调用的必读文件清单与提示词模板

### 4.1 每次调用必读文件清单（不写死版本号，R16）

由于每次 `agy -p` 从干净上下文开始，脚本在组装提示词时先通过 `docs/meta-logic-v*.md` 和 `docs/implementation-plan-v*.md` 机械定位唯一规范文件与唯一计划文件，并在提示词开头注入必读清单（严禁读取 `docs/draft/` 作为依据）：

1. **两个角色共同必读（每次调用均必读）**：
   - `AGENTS.md`（全文，含工作原则、需求闭环、规范依据与自动推进硬性规矩）
   - 当前实施计划（由脚本机械定位的唯一 `docs/implementation-plan-v*.md`：总览、当前阶段与当前步骤所在节、第五节测试设计、第六节验证台设计、第八节每一步的统一做法）
   - `AGENTS.md` 第 5 节指定的规范文件（由脚本机械定位的唯一 `docs/meta-logic-v*.md`：版本说明，以及当前步骤“规范”列指向的章节及关联规则）
   - `docs/milestones/stage-*.md` 第 4 节（已完成各阶段里程碑复盘 C 部分结论的唯一真源，如 `stage-2.md`、`stage-3.md`、`stage-4.md`）与 `docs/process/decisions.md`（历次用户拍板决定全文）
   - `docs/tests/README.md`（用例文件格式、各层能力输入/结果/错误码约定、casecheck 全量核对完整命令与临时库验证命令）
   - `docs/design/build-progress.md`（交付说明格式 `baton-delivery/1`；每一步都要写 `docs/delivery/<步骤>.json`，由拆分实施子目标时排在最后一个子目标、核验时逐项核对文字与实际一致）
2. **按步骤领域附加必读**：
   - 交换格式与导入导出相关：`docs/design/exchange-format.md`、`docs/design/import-export.md`、`docs/design/types/builtin.json`、`docs/design/types/samples.json`、`docs/design/types/goal.json`
   - 库表、迁移与存储相关：`docs/design/db-schema.md`、`docs/design/db/type-library.sql`
   - 接口与页面相关：`docs/design/type-library-api.md`、`docs/design/type-library-pages.md`
3. **角色专属必读**：
   - **审查者每次调用额外必读**：`docs/process/review-checklist.md`（全文逐项核查），以及当前步骤在 `<step_dir>/` 中已产出的全部历史文件（含 `VERIFY_SUITE` 产出的 `05b-suite-r<r>.*` 全套验证日志）。
   - **实施者每次调用额外必读**：`<step_dir>/` 中当前阶段对应的提示词文件（`01-plan-prompt.md` / `04-impl-subgoal-<s>.md`）、已通过的方案与审查意见（`02-plan-r<p>.md`、`03-review-plan-r<p>.md`），以及 `FIX_LOOP` 时的 `05b-suite-r<r-1>` 失败日志或 `06-verify-r<r-1>.md`。

### 4.2 调用命令模板与提示词骨架

#### A. CLI 子进程调用模板（Python 列表参数，不经 shell 拼接）

```python
env = os.environ.copy()
env["BATON_AUTO_PIPELINE"] = "1"
env["PYTHONDONTWRITEBYTECODE"] = "1"

cmd = [
    "/Users/miao/.gemini/bin/agy",
    "-p", prompt_text,
    "--model", model_slug,          # 审查者: "claude-opus-5-5-high" | 实施者: "gemini-4-carbon-high"
    "--effort", "high",
    "--output-format", "json",
    "--print-timeout", f"{timeout_seconds}s",
    "--disable-slash-commands",
    "--settings", str(repo_root / "scripts/auto_pipeline/settings/agy-autonomous-settings.json"),
]
if json_schema_path is not None:
    cmd.extend(["--json-schema", str(json_schema_path)])
```

#### B. 审查者提示词模板（以 `VERIFY_IMPL` 独立核验为例，R1–R3、R5–R6、R9、R12、R16）

```markdown
你是 Baton 自动推进框架中的独立审查者（只读角色）。
当前工作目录：`/Users/miao/Work/me/baton/.worktrees/review-verify`（已检出远端分支 `origin/step-{{STEP_SLUG}}`，提交 `{{SUITE_SHA}}`；基线 `origin/main` 为 `{{BASE_MAIN_SHA}}`）。

## 硬性边界（调度脚本将在你退出后按白名单做机械校验，违反任一条立即停机）
1. 严禁修改、新建或删除仓库工作树内的任何文件；严禁执行 `git commit`、`git push`、`git checkout`、`git reset` 等改变本地分支/标签或远端引用的命令；需要写临时核对脚本时，只能在 `/tmp/baton-review-{{RUN_ID}}-{{STEP_SLUG}}/` 下编写和运行。
2. 严禁调用 `scripts/req-cli.py`（需求单已由调度脚本统一建单与回写）；严禁执行 `./bin/restart.sh`、`./bin/start.sh`、`./bin/stop.sh`（8080 服务只由调度脚本启停，你只能用 `lsof` 只读查看状态）；若你在核验中临时启动过其他端口的测试进程，退出前必须全部停止，不得留下任何遗留 Java 监听进程。
3. 严禁向 8080 正式服务的任何写接口发请求，严禁对正式库 `baton` 执行任何写 SQL，严禁启动连接正式库 `baton` 的服务实例，严禁调用任何浏览器或 MCP 工具。
4. MySQL 实测必须使用 `baton_check_` 开头的独立临时库，验证完毕后必须 `DROP DATABASE` 并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认输出为空。
5. 禁止使用 `rm -rf`。

## 第一步：只读检查 8080 监听并通读必读文件
1. 执行 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 只读确认 8080 服务在线（若未在线，不要自行启动，直接在结论中报 `ESCALATE_USER`）。
2. 依次完整读取：
   - `/Users/miao/Work/me/baton/AGENTS.md`
   - `/Users/miao/Work/me/baton/docs/process/review-checklist.md`
   - `/Users/miao/Work/me/baton/docs/milestones/stage-2.md`（第 4 节）与 `/Users/miao/Work/me/baton/docs/process/decisions.md`
   - 当前实施计划 `{{PLAN_REL_PATH}}`（重点看步骤 `{{STEP_ID}}`：计划行原文 `{{PLAN_ROW_TEXT}}`）
   - `AGENTS.md` 第 5 节指定的规范文件 `{{SPEC_REL_PATH}}`（重点看章节 `{{SPEC_SECTION}}`）
   - `docs/tests/README.md`
   - 本步历史记录：`{{STEP_DIR}}/02-plan-r{{PLAN_ROUND}}.md`、`{{STEP_DIR}}/03-review-plan-r{{PLAN_ROUND}}.md`、实施回报 `{{IMPL_REPORT_PATHS}}`，以及调度脚本刚在 `.worktrees/suite-{{STEP_SLUG}}` 跑通的全套验证结果 `{{SUITE_SUMMARY_PATH}}` 与三份日志。

## 第二步：独立专项核验（不以实施者回报为准，关键核对亲自执行并取当次输出）
1. 运行 `git log --stat {{BASE_MAIN_SHA}}..HEAD`、`git diff --name-status -M {{BASE_MAIN_SHA}}..HEAD` 与 `git diff {{BASE_MAIN_SHA}}..HEAD`：核对受保护路径（本步 `allow_paths` 为 `{{ALLOW_PATHS_JSON}}`），逐个提交、逐行审查代码与测试。
2. 审阅 `VERIFY_SUITE` 已跑通的 `./bin/check.sh`、临时库 `@Tag("mysql")` 测试与 casecheck 全量核对（`python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types`）日志；按 `docs/process/review-checklist.md` 开展本步专项核对（参考实现或 `/tmp` 下独立脚本双算对照、反例测试真能抓错、`lang.*` 纯 Jackson 独立编译；若本步为 `x.0` 用例设计步，必须严格执行规程“用例设计步骤（x.0）”一章的全部条目，含 `/tmp` 脚本双向规范规则差集核对；若本步新增了 Flyway 迁移文件，必须在 `baton_check_` 临时库实测迁移前后的表行数变化以填写 `declared_db_delta`）。你可按需重跑任何验证命令。
3. 逐项核对实施者回报中的文件名、哈希、计数是否与实测一致，且是否包含“与方案不一致之处”一节。

## 第三步：按 JSON Schema 输出结构化结论（严守 R12 判定口径，不粉饰太平）
- 每条审查发现必须标明 `severity`：`BLOCKING`（需要修改的问题）或 `NON_BLOCKING`（无需修改本步代码/文档、留作里程碑复盘参考的观察）。
- **凡有任何需要修改之处，一律标为 `BLOCKING` 并判 `verdict = "REVISE"`；严禁“判 `PASS` 但附修改建议”**（`PASS` 带 `BLOCKING` 或 `REVISE` 无 `BLOCKING` 均会被脚本判为自相矛盾直接停机）。
- **严格收紧 `ESCALATE_USER` 硬阻断边界（`DEC-20261229-02`）**：仅当发现不修改规范文件就无法合法实现（置 `needs_spec_change = true`），或未放行的既有受保护测试用例存在与规范硬冲突的错误期望必然导致 `VERIFY_SUITE` 死锁（置 `needs_product_decision = true`）时，才判 `verdict = "ESCALATE_USER"`；凡不触犯硬阻断的设计、接口、库表、跨步衔接与页面交互取舍，均在 `GEN_PLAN_PROMPT` 按项目价值观（规范零章 1–12 条与第六章原则）及五项工程核心价值观（可靠有界终止、可信认识论保真、显式状态门卫防 `409` 并发覆盖、机械确定与正交局部性、单一真源与同构架构）自主裁决写入方案提示词，严禁因存在多种可行做法而判 `ESCALATE_USER` 停机。
报告正文末尾必须包含“与提示不一致之处”一节（无则写“无”），所有数字、哈希、进程号必须直接取自当次命令输出。
```

#### C. 实施者提示词模板（第一阶段出方案 & 第二阶段单子目标实施，R1、R5、R6、R16）

- **第一阶段（`DRAFT_PLAN`）模板核心段落**：
  - 绑定工作目录（正式模式 `.worktrees/step-{{STEP_SLUG}}`，试运行 `.worktrees/dryrun-ro`）；
  - 第一步只读执行 `lsof -nP -iTCP:8080 -sTCP:LISTEN` 查看 `8080` 状态（**不执行 `restart.sh`，不调用 `scripts/req-cli.py` 建单或改单**）；
  - 第二步通读必读文件、对应 `reference_*.py` 参考实现（逐函数对齐，禁脑补协议字段）与相关现有代码；
  - 第三步先在仓库外 `/tmp/baton-draft-{{RUN_ID}}-{{STEP_SLUG}}/plan-draft.md` 落盘方案草稿，输出前强制运行只读机械自检（既有路径/符号/`pom.xml` 属性 `grep` 存在性核对、交付说明草案 `baton-delivery/1` 键与字数脚本预检、跨子目标 `R6` 中间态显式排除 `RealRepositoryDeliveryTest` 与 `ProgressControllerTests`、第 2 版起亲自运行 `diff -u <上一版> plan-draft.md` 逐 hunk 生成 `## 本版改动清单`），自检通过后原样输出完整方案（按 `01-plan-prompt.md` 已按价值观确定的口径给出单一明确设计；仅当发现规范自相矛盾或未放行受保护用例硬冲突时如实指出）；
  - 硬性约束：本阶段只出方案，**严禁修改或新建任何仓库工作树文件，严禁 `git commit` 或 `git push`，严禁触碰 `main` 或正式库任何表（含 `requirement` 表），严禁调用浏览器/MCP 工具或留存临时监听进程**；末尾必含“与提示不一致之处”一节。
- **第二阶段（`IMPLEMENT` / `FIX_LOOP` 单原子子目标）模板核心段落**：
  - 绑定工作目录 `.worktrees/step-{{STEP_SLUG}}`（分支 `step-{{STEP_SLUG}}`）；
  - 明确仅实现当前原子子目标 `subgoal {{S}}/{{M}}`；**不调用 `scripts/req-cli.py`，不启停 `8080` 服务**；
  - 提交前在步骤工作树跑通 `mvn -f server/pom.xml test`、`./bin/check.sh`（涉及 `web/` 或接口时必跑）、`baton_check_` 临时库上的 `@Tag("mysql")` 测试（用完删库并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认为空）、casecheck 全量核对完整命令（`python3 docs/tests/tools/casecheck.py server/src/test/resources/lang --coverage docs/tests/coverage.md --reference --samples docs/design/types`），并批判性核查 `git status` 与完整 `git diff`；
  - 恰好形成 **1 个新提交**（提交说明首行含步骤号 `{{STEP_ID}}`，修正轮严禁 `--amend`），并立即执行 `git push -u origin step-{{STEP_SLUG}}`；
  - 硬性禁止：严禁切换或触碰 `main`、严禁推送 `main`、严禁触碰第 5.3 节受保护路径（除非在 `{{ALLOW_PATHS_JSON}}` 白名单内）、严禁为了通过而改用例期望、严禁使用 `rm -rf`、严禁留存任何自启的临时 Java 监听进程、严禁在正式库执行写操作；回报中的文件名、进程号、哈希、计数一律直接取自当次命令输出，末尾必含“与方案不一致之处”一节。

---

## 5. 工作区隔离、受保护路径与机械防篡改机制

### 5.1 审查者与全套验证的物理隔离及“不改仓库”比对口径（R2、R7）

1. **物理工作树分离**：
   - 方案阶段（`GEN_PLAN_PROMPT`、`REVIEW_PLAN`、`GEN_IMPL_PROMPT`）：审查者在 `.worktrees/review-ro`（检出 `base_main_sha` 的分离头工作树）运行；`--dry-run-step` 试运行实施者在 `.worktrees/dryrun-ro`（检出 `base_main_sha` 的分离头工作树）运行。
   - 脚本全套验证阶段（`VERIFY_SUITE`）：脚本先 `git fetch origin --prune`，在独立分离头工作树 `.worktrees/suite-<slug>` 检出远端真实推送头 `origin/step-<slug>`（`suite_sha`）并亲自运行全套测试。
   - 独立核验阶段（`VERIFY_IMPL`）：脚本在独立分离头工作树 `.worktrees/review-verify` 检出同一个 `suite_sha`，审查者不共享实施者工作树的任何本地状态；且 `MERGE_STAGE_1` 强制要求 `verified_sha == suite_sha == origin/step-<slug>`。
2. **“不改仓库”的精确比对口径（R7）**：
   - 只读阶段调用前后，引用快照固定比较 `git for-each-ref refs/heads refs/tags` 与 `git ls-remote --heads origin`，**不比较 `refs/remotes`**（避免审查者执行只读 `git fetch` 更新远端跟踪引用时造成误报）。
   - 同时核对所有在用工作树的 `git status --porcelain` 均为空。

### 5.2 实施者不得改动 `main`、分支落后处理与四项提交核对（R14）

1. **`main` 锚定核对与分支落后规则（R14）**：
   - 步骤开始时记录 `base_main_sha = git rev-parse origin/main`。
   - 每次调用前后先 `git fetch origin`，核对主工作区分支仍为 `main`、`main == origin/main == base_main_sha` 且主工作区 `git status --porcelain == ""`。
   - **分支落后 `main` 时一律停机**：步骤进行期间一旦发现 `origin/main != base_main_sha`（外部合入了新提交），脚本**绝不自动变基或自动重建**，立即停下并通知用户，由交互会话按用户 2026-12-16 定下的规则处理（不变基、不强推；从最新 `main` 新建分支，按原顺序逐个 `git cherry-pick`，用 `git show <sha> | git patch-id --stable` 逐个核对补丁一致，推送新分支后删除原分支；有冲突或补丁不一致即停下）。
2. **每轮实施后的四项提交与推送核对**：
   - 在 `IMPLEMENT` 和 `FIX_LOOP` 的每次子目标调用返回后，脚本先 `git fetch origin`，逐项核对：
     1. **工作区干净**：`git -C .worktrees/step-<slug> status --porcelain` 为空；
     2. **本地分支头等于远端分支头**：`HEAD == refs/remotes/origin/step-<slug>`；
     3. **新增提交恰好 1 个且说明带步骤号**：`git rev-list --count <prev_anchor>..HEAD == 1`，且 `git log -1 --format=%s HEAD` 含当前步骤号 `<step_id>`；
     4. **远端原分支头是新分支头的祖先**：`git merge-base --is-ancestor <prev_anchor> HEAD` 退出码为 `0`（杜绝 `amend`、变基改写已推提交和强推）。

### 5.3 受保护路径白名单护栏（R5、R17）

在 `IMPLEMENT`、`FIX_LOOP`、`VERIFY_SUITE` 与 `MERGE_STAGE_1` 中，脚本对步骤分支统一执行 `git -c core.quotePath=false diff --name-status -M -z <base_main_sha>..HEAD` 并按 NUL（`\0`）逐记录解析（`R*`/`C*` 状态码后跟源路径与目标路径两个字段，同时检查旧路径与新路径；`A`/`D`/`M`/`T` 状态码后跟单个路径字段；遇到任何不认识的状态码或记录结构不完整一律按第 7 类判停；新增 Flyway 迁移检测 `has_new_flyway_migrations` 同样使用 `-z` 解析），彻底防止非 ASCII 文件名被八进制引号转义后绕过路径匹配：

1. **永久不可放行路径（任何队列配置均不可豁免，触碰即停机）**：
   - 规范文件：`docs/meta-logic-*.md`
   - 实施计划：`docs/implementation-plan-*.md`
   - 协作约定：`AGENTS.md`
   - 自动推进框架自身：`scripts/auto-pipeline.py`、`scripts/auto_pipeline/**`、`docs/process/**`、`docs/design/auto-pipeline.md`、`.agents/**`
2. **默认受保护、仅允许队列条目 `allow_paths` 显式放行的路径**：
   - 测试用例、回放与语料清单：`server/src/test/resources/lang/TC-*.json`、`server/src/test/resources/lang/*.jsonl`、`server/src/test/resources/lang/*.tsv`（及 `server/src/test/resources/lang/**` 下的同类期望文件）
   - 测试核对工具与参考实现：`docs/tests/tools/**`
   - 依据：当前实施计划第八节第 4 条——实现以用例为验收标准，绝不能为了测试通过而改期望；仅在 `x.0` 用例设计步骤（如 `3.0` 的 `allow_paths`）中按白名单放行对应新用例文件。常规实施步骤若发现既有受保护用例有误，必须由审查者判 `ESCALATE_USER` 停下交用户决定。

### 5.4 正式库整库快照护栏与 `8080` 服务进程护栏（R4、R6）

1. **正式库 `COUNT(*) + CHECKSUM TABLE` 整库快照与步骤前只读备份（R4）**：
   - 快照只读采集 `baton` 库每张基础表的 `COUNT(*)` 与 `CHECKSUM TABLE` 值，以及 `flyway_schema_history` 最后一行。不仅能抓到行数增减，也能抓到“行数不变但单行字段被篡改”的任何写入。
   - 步骤开始（`PREFLIGHT` 正式模式）执行 `mysqldump --single-transaction baton > <step_dir>/00-prod-backup.sql` 只读备份；备份仅作事后人工恢复参考，脚本绝不自动执行恢复。
   - 每一次模型调用前后，整库快照（含 `requirement` 表）必须完全相等。
2. **`8080` 服务只由脚本启停与遗留 Java 监听进程清零（R6）**：
   - 脚本启动 `./bin/restart.sh` 时固定传 `start_new_session=True`，使服务脱离调度脚本的进程会话，框架退出或被中断时不影响 `8080` 正式服务。
   - 每次调用前记录 `8080` 监听 Java 进程号 `pid_8080`；调用后用 `lsof -nP -iTCP -sTCP:LISTEN` 核对：① `8080` 仍由 `pid_8080` 唯一监听；② 全机不存在除 `pid_8080` 以外由本次环境遗留的其他 Java TCP 监听进程（模型在自测或核验中启动的任何临时端口实例必须在退出前自行关闭，否则判停）。

---

## 6. 仓库外运行记录、单实例锁、运行方式与断点续跑

### 6.1 运行目录结构（仓库之外：`~/baton-runs/`）

所有运行态日志、锁文件、备份、提示词输入、模型输出、全套验证日志与非阻塞观察汇总均存放在 `~/baton-runs/` 下，**`~/baton-runs/` 永不自动删除**；脚本清理 `/tmp` 临时目录时不使用 `rm -rf`，只允许删除 `/tmp/baton-` 开头的路径并在代码里强制断言路径前缀：

```text
~/baton-runs/
  .pipeline.lock                    # 单实例运行锁（记录持有者 PID、run_id、启动时间；启动时用当次 ps 核对）
  completed-steps.jsonl             # 跨运行完成台账（只追加：step_id、merged_sha、run_id、req_code、completed_at）
  latest -> 20261216-150000
  20261216-150000/
    run-config.json                 # 启动参数、模式、规范与计划定位结果、agy 版本、超时配置
    state.json                      # 原子更新的状态机断点文件（白名单阶段名、轮次、锚点哈希、suite_sha、verified_sha、pre_restart_pid 等）
    pipeline.log                    # 调度器时间线主日志
    calls.jsonl                     # 每次 agy / suite / git / restart 调用的摘要索引
    observations.md                 # R12：各轮审查中 NON_BLOCKING 观察项的自动汇总，供里程碑复盘使用
    HALTED.md                       # 停机时生成的精确原因、现场锚点与恢复指引
    ABANDONED.md                    # 执行 --abandon 放弃运行时记录的时间、原因、停下阶段与代码及现场残留清单
    steps/
      2.11/
        00-preflight.json
        00-prod-backup.sql          # R4：步骤开始前 mysqldump --single-transaction baton 只读备份
        01-gen-plan-prompt.{in.md,out.json,err.log,meta.json}
        01-plan-prompt.md
        02-draft-plan-r1.{in.md,out.json,err.log,meta.json}
        02-plan-r1.md
        03-review-plan-r1.{in.md,out.json,err.log,meta.json,md}
        04-gen-impl-prompt.{in.md,out.json,err.log,meta.json}
        04-impl-subgoals.json
        04-impl-subgoal-1.md
        05-impl-s1.{in.md,out.json,err.log,meta.json,report.md,guard.json}
        05b-suite-r0.{json,check.log,mysql.log,casecheck.log}
        06-verify-r0.{in.md,out.json,err.log,meta.json,md,guard.json}
        08-pre-restart-db.json
        08-merge-stage1.log
        08-merge-stage2.log
        08-merge-stage3.json
```

### 6.2 单实例锁、运行方式、中断恢复与上报与放弃（R11）

1. **单实例运行锁（当次 `ps` 核验与残留锁接管）**：
   - 脚本启动任何写状态模式（`--run`、`--step`、`--resume`、`--abandon`、`--dry-run-step`）时，检查 `~/baton-runs/.pipeline.lock`。
   - 若锁文件存在，读取其中的 `pid` 并执行当次 `ps -p <pid> -o pid=,command=` 核对：
     - 进程仍存活 → 拒绝启动并报错退出（绝不并发双跑）；
     - 进程已不存在 → 判定为上次异常中断留下的残留锁，将接管记录写入 `pipeline.log` 后原子覆写新锁，正常结束或停机时释放锁。
2. **正式运行方式、AI 会话独立进程组启动与 Antigravity 重启应对（R11）**：
   - 3.0 试运行实测：从命令会话里放到后台启动时，外层 shell 会被挂断信号（`SIGHUP`）终止；而在 AI 会话的命令执行工具中，工具调用结束回收时还会清理同一进程组内的后台子进程（单纯 `nohup ... &` 仍留在原进程组可能被一并杀掉）；Antigravity 升级或重启时也会终止它启动的子进程。因此须按启动入口区分：
     - **在用户独立系统终端启动**：推荐使用 `nohup` 脱离终端会话（内层 `caffeinate -i` 防止 macOS 空闲休眠）：
       ```bash
       mkdir -p ~/baton-launch
       nohup /bin/sh -c 'caffeinate -i python3 scripts/auto-pipeline.py --step 2.11; echo "PIPELINE_EXIT=$?"' \
         > ~/baton-launch/$(date +%Y%m%d-%H%M%S)-step-2.11.log 2>&1 < /dev/null &
       echo "LAUNCHED_PID=$!"
       ```
     - **从 AI 会话（命令执行工具）启动后台流水线**：**必须使用 Python `subprocess.Popen(..., start_new_session=True, stdin=subprocess.DEVNULL, close_fds=True)`** 调用 `setsid` 建立全新会话与独立进程组（顶层脱离原命令进程组，内层同样包裹 `caffeinate -i`），严禁仅用 shell `&` 后台化：
       ```bash
       mkdir -p ~/baton-launch && python3 - <<'EOF'
       import datetime, pathlib, subprocess
       log = pathlib.Path.home() / "baton-launch" / f"{datetime.datetime.now():%Y%m%d-%H%M%S}-pipeline.log"
       f = open(log, "ab")
       p = subprocess.Popen(
           ["/bin/sh", "-c", 'caffeinate -i python3 scripts/auto-pipeline.py --resume latest; echo "PIPELINE_EXIT=$?"'],
           cwd="/Users/miao/Work/me/baton",
           stdin=subprocess.DEVNULL,
           stdout=f,
           stderr=subprocess.STDOUT,
           start_new_session=True,
           close_fds=True,
       )
       print("LAUNCHED_PID=", p.pid, "LOG=", log)
       EOF
       ```
     - **状态判定口径**：控制台输出（含 `~/baton-launch/*.log`）只作参考，运行状态一律以 `python3 scripts/auto-pipeline.py --status` 和 `~/baton-runs/latest/` 下的文件为准。
     - **前台直接运行说明**：在终端前台直接运行（如 `caffeinate -i python3 scripts/auto-pipeline.py --run`）仍然可以，但会被 Antigravity 升级或重启打断。
   - 异常中断应对：即便进程被外部终止（2026-12-15 与 3.0 试运行期间均实测验证），框架仅靠三项既有机制稳妥应对，不另加守护复杂度：
     1. `./bin/restart.sh` 由脚本以 `start_new_session=True` 启动（且每次调用前脚本都会检查并确保 `8080` 在线）；
     2. 残留锁在下一次启动时通过当次 `ps` 核验自动识别并接管；
     3. **中断后一律用 `--resume`，不要新开 `--run`；`--run`（及 `--step`）会拒绝在未结束的运行旁新开**：
        - `--run` 与 `--step` 启动前会扫描 `~/baton-runs/*/state.json`：一旦存在状态为 `RUNNING` 或 `HALTED_FOR_USER`、且不是试运行（`mode != "dry-run-step"`）的运行实例，立即拒绝新开（退出码 `20`）并提示使用 `--resume <运行目录>`；状态为 `COMPLETED` 或 `ABANDONED` 的运行均视为已结束（`--status` 可直接查看当前状态，含 `ABANDONED`）；
        - 即使前一次运行已结束、日后重新执行 `--run`，脚本在开始任何 `PLAN_STEP` 前也会先查跨运行完成台账 `~/baton-runs/completed-steps.jsonl`：已登记且 `merged_sha` 是 `origin/main` 祖先的步骤自动跳过（记日志、不重复建单），而 `merged_sha` 不在 `origin/main` 上或台账含坏行/缺字段时立即按第 7 类判停；
        - 因此被中断或门禁停驻后，应先执行：
          ```bash
          python3 scripts/auto-pipeline.py --status
          ```
          查看中断时刻所处阶段与现场状态，再按上述推荐方式（独立终端用 `nohup`，AI 会话内用 `subprocess.Popen(..., start_new_session=True)`）执行 `--resume latest`：
          ```bash
          mkdir -p ~/baton-launch
          nohup /bin/sh -c 'caffeinate -i python3 scripts/auto-pipeline.py --resume latest; echo "PIPELINE_EXIT=$?"' \
            > ~/baton-launch/$(date +%Y%m%d-%H%M%S)-resume.log 2>&1 < /dev/null &
          echo "LAUNCHED_PID=$!"
          ```
          若中断发生在模型写工作树半途导致现场与 `state.json` 锚点不一致（如存在未提交脏文件或未推送本地提交），`--resume` 会按白名单核对直接拒绝续跑并打印精确不一致项，交由人工清理或确认后再恢复。
3. **上报与放弃（上报以后的处理流程）**：
   - **实施之前的阶段因类别 1（需修改规范）或类别 2（需产品/用例裁决）停下时**：
     1. 用户作出决定后，先把答复写进 `docs/process/decisions.md`（或修改规范）并合入 `main`；
     2. 再按上述推荐方式（独立终端用 `nohup`，AI 会话内用 `subprocess.Popen(..., start_new_session=True)`）执行 `--resume latest` 续跑：
        - 若答复尚未合入（`origin/main` 仍等于 `base_main_sha`），脚本以错误码 `RESUME_ESCALATION_UNANSWERED`（退出码 `20`）拒绝续跑，提示先将答复写进 `docs/process/decisions.md`（或修改规范）并合入 `main`；
        - 答复已合入 `main` 后，脚本更新基线并按下表按上报时所处阶段处理（`plan_fix_round` 仍只统计判返工 `REVISE` 的次数，上限不变；不新增 `state.json` 键；任何已有文件都不覆盖；`DRAFT_PLAN` 与 `REVIEW_PLAN` 提示词均要求 `docs/process/decisions.md` 中针对本步的决定必须照办，违反者判为阻塞项）：

          | 上报时所处阶段 | 答复合入 `main` 后续跑 |
          |---|---|
          | `GEN_PLAN_PROMPT` | 留在 `GEN_PLAN_PROMPT`，在新基线上重新生成方案提示词（此时 `01-plan-prompt.md` 应当不存在，存在则判停） |
          | `REVIEW_PLAN` | 回到 `DRAFT_PLAN`，写出 `r<k+1>`，附上最新一份审查意见 |
          | `GEN_IMPL_PROMPT` | 回到 `DRAFT_PLAN`，写出 `r<k+1>`，按新决定或新规范修订方案；方案提示词要附上最新一份审查意见，**以及触发上报的那次 `04-gen-impl-prompt*.out.json` 中的 `escalation_reason`** |
          | 其他实施前阶段 | 不应出现类别 1、2 停机；出现了就按第 7 类判停 |
   - **实施及之后的阶段因类别 1 或类别 2 上报停下时**：
     1. 一律不允许 `--resume`（续跑会被 `RESUME_ESCALATION_POST_IMPL` 拒绝，退出码 `20`）；
     2. 先执行放弃运行命令：
        ```bash
        python3 scripts/auto-pipeline.py --abandon <运行目录|latest> --reason "<原因>"
        ```
        - `--abandon` 必须持有单实例锁，且只接受状态为 `HALTED_FOR_USER` 的运行；若本步已经合入（`verified_sha` 不为空且是 `origin/main` 的祖先，或处于 `MERGE_STAGE_2` / `MERGE_STAGE_3`），以 `ABANDON_REFUSED_ALREADY_MERGED`（退出码 `20`）拒绝放弃（已合入只能用 `--resume` 把核对做完）；
        - 放弃成功后，脚本将 `state.json` 的 `status` 改为 `ABANDONED`（不新增状态键），把原因写入 `pipeline.log`，并生成 `ABANDONED.md` 记录时间、原因、停下时的阶段与代码以及现场残留清单（本地与远端的 `step-<slug>` 分支、`.worktrees` 下与本步相关的工作树、本步的需求单号），**不删除任何分支、工作树和文件，也不改需求单**；
     3. 手工清理残留的远端/本地 `step-<slug>` 分支与工作树（若远端 `step-<slug>` 未清理，新跑 `PREFLIGHT` 会以 `STEP_REMOTE_BRANCH_EXISTS` 停下提示先清理残留），把决定写进 `docs/process/decisions.md`（或修改规范）并合入 `main` 后，再重新开始该步。
4. **运行期间的注意事项**：
   - 每次模型调用前后都会比对正式库 `baton` 的整库快照（含 `requirement` 表）。运行期间，不要在 baton 工作区的交互会话里调用 `req-cli.py` 建单或改单，也不要做任何写正式库的操作，否则正在进行的调用会以第 4 类停下。
   - 每次调用后会核对“全机除 8080 服务外没有任何 Java TCP 监听进程”。运行期间不要启动 IDE 自带的 Java 服务或其他 Java 项目。
   - 运行期间不要手动重启 8080，也不要往 `main` 推送。

### 6.3 上限与重试参数

| 控制项 | 设定值 | 超限或失败行为 |
|---|---|---|
| 单步骤方案修订轮数上限 | 最多修正 **3 轮**，即最多 4 版方案（`plan_fix_round` 只统计判返工 `REVISE` 的次数，不受上报续跑影响；由 2 轮提高到 3 轮见 `DEC-20261221-02`） | `plan_fix_round >= 3` 后 `REVIEW_PLAN` 仍判 `REVISE` → 立即停下并通知用户；上限提高后，或用户按次批准多给一轮后可续跑（第 6.4 节） |
| 单步骤代码修正轮数上限 | 最多修正 **2 轮**（初次实施 + 最多 2 轮 `FIX_LOOP`，`VERIFY_SUITE` 失败与 `VERIFY_IMPL` 返工共享该计数） | `impl_fix_round >= 2` 后 `VERIFY_SUITE` 或 `VERIFY_IMPL` 仍未通过 → 立即停下并通知用户 |
| 单次 `agy -p` 调用超时 | 生成提示词 `30m`（`1800s`）；出方案/审方案 `50m`（`3000s`）；实施/独立核验 `90m`（`5400s`）。传 `--print-timeout`，外层 Python `subprocess` 另以独立进程组启动（`start_new_session=True`）并加 `+60s` 硬超时按进程组（`os.killpg`）销毁兜底 | 按白名单精确判定打印超时（外层硬超时、`finished_reason == "print_timeout"`、`AGY_ERROR` `reason == "print_timeout"` / `status == "DEADLINE_EXCEEDED"`，或无明确非超时错误时的 `rc=3`），不误切备用模型，按下方常规重试规则处理 |
| 审查者主模型额度耗尽自动回退 | 主模型 `claude-opus-5-5-high` → 备用模型 `gemini-4-carbon-high`（同进程记忆，新进程重探主模型） | 主模型命中额度耗尽白名单（`429` / `RESOURCE_EXHAUSTED` + `quota` / `third-party quota reached` / `third-party usage limit reached`）时：若 `can_retry_fn()` 为 `False` 立即抛第 7 类 `DIRTY_STATE_NO_RETRY` 停机；满足安全条件则将主模型失败文件不覆盖归档为 `<prefix>.quota-primary[N].{out.json,err.log,meta.json}`，切换备用模型执行并享有完整常规重试预算（首次 + 1 次重试），在 `pipeline.log` 与 `calls.jsonl`（`model` + `fallback_from`）记录 |
| 模型调用、认证或远端 Git 操作失败重试 | `agy -p` 瞬时网络/上游异常按 **`(30s, 60s, 90s, 120s, 180s)` 最多延迟重试 5 次**（`DEC-20261231-01`）；非网络常规异常**仅重试 1 次**（间隔 `10s`）；远端 Git 网络操作**最多重试 5 次**（间隔 `25s`，`DEC-20261230-01`） | 每次重试前均先调用 `can_retry_fn()`（只读阶段核对只读快照与正式库未变；写工作树阶段核对工作树干净、无未推送本地提交且正式库未变，不满足立即按第 7 类 `DIRTY_STATE_NO_RETRY` 停机），并将前序失败文件不覆盖归档为 `.attempt<k>.*`；重试预算耗尽仍失败 → 按第 5 类立即停下并通知用户 |

### 6.4 断点续跑与放弃核对规则（`--resume` / `--abandon`，R11、R14、R17）

1. **原子断点持久化**：每次状态转移先写 `state.json.tmp` 并 `fsync`，再 `os.replace` 原子替换为 `state.json`。`state.json` 中的全部键集合（含 `pre_restart_pid`，不新增多余键）、`phase` 与 `status`（`RUNNING` / `HALTED_FOR_USER` / `COMPLETED` / `DRY_RUN_DONE` / `ABANDONED`）必须在固定白名单集合内，出现未知阶段名、未知状态、未知键或缺失锚点字段一律判停（R17）。已处于 `ABANDONED` 的运行禁止 `--resume`。
2. **续跑现场白名单核对**：
   - **情形 A（门禁已解除或实施前阶段上报已答复）**：
     - 若停下类别为 `1` 或 `2`：处于实施及之后的阶段时，不论 `origin/main` 是否前进，一律最先以 `RESUME_ESCALATION_POST_IMPL`（退出码 `20`）拒绝续跑并提示先 `--abandon`；处于实施之前的阶段但 `origin/main == base_main_sha`（答复未合入）时，以 `RESUME_ESCALATION_UNANSWERED`（退出码 `20`）拒绝续跑；拒绝续跑时 `state.json` 与 `HALTED.md` 一字不改；
     - 上次停在 `USER_DECISION_GATE`、`MILESTONE_GATE` 或实施前阶段（步骤分支尚无任何提交），且用户已将快进更新合入 `origin/main`：脚本清理旧基线本地步骤分支、将 `review-ro` 同步到新基线，更新 `base_main_sha` 为最新 `origin/main`。若停下类别为 `1` 或 `2`，按下表（与第 6.2 节同一张表、相同措辞）决定续跑阶段：

       | 上报时所处阶段 | 答复合入 `main` 后续跑 |
       |---|---|
       | `GEN_PLAN_PROMPT` | 留在 `GEN_PLAN_PROMPT`，在新基线上重新生成方案提示词（此时 `01-plan-prompt.md` 应当不存在，存在则判停） |
       | `REVIEW_PLAN` | 回到 `DRAFT_PLAN`，写出 `r<k+1>`，附上最新一份审查意见 |
       | `GEN_IMPL_PROMPT` | 回到 `DRAFT_PLAN`，写出 `r<k+1>`，按新决定或新规范修订方案；方案提示词要附上最新一份审查意见，**以及触发上报的那次 `04-gen-impl-prompt*.out.json` 中的 `escalation_reason`** |
       | 其他实施前阶段 | 不应出现类别 1、2 停机；出现了就按第 7 类判停 |

     - 停在类别 3 `PLAN_FIX_ROUNDS_EXCEEDED`（方案修订轮数用完）时，有两种续跑方式，其余一律拒绝：
       1. **上限已经提高**（`plan_fix_round < MAX_PLAN_FIX_ROUNDS`）：直接 `--resume`（`DEC-20261221-02`）。
       2. **用户按次批准多给一轮**（`DEC-20261221-03`）：上限未提高时，先把一条批准决定合入 `main`，再用 `--resume latest --grant-plan-round <决定编号>` 续跑。脚本只读核对：`main` 上的 `docs/process/decisions.md` 恰有一个以 `## <决定编号>：` 开头的标题，且该条（到下一个 `## DEC-` 标题为止）写明带反引号的步骤编号与运行号；该决定编号不在步骤目录的批准台账 `plan-round-grants.jsonl` 中（每多给一轮都要一条新的决定）。上限已经高于已修订轮数时带此选项，以第 7 类 `GRANT_PLAN_ROUND_UNNEEDED` 拒绝；停下代码不是 `PLAN_FIX_ROUNDS_EXCEEDED` 时带此选项，以第 7 类 `GRANT_PLAN_ROUND_NOT_APPLICABLE` 拒绝。
       两种方式都先只读核对：阶段为 `REVIEW_PLAN`；步骤目录中方案与审查的最大编号都恰为 `plan_fix_round + 1`；该轮审查的结论为 `REVISE`。任一不符按第 7 类拒绝。核对全部通过后计入这次返工（`plan_fix_round += 1`），回到 `DRAFT_PLAN`，在最新一版方案上写出下一版；批准多给一轮的，另向批准台账追加一行（决定编号、步骤、批准前轮数、`main` 哈希、时间），并写日志“按决定 <编号> 批准多给一轮”。拒绝续跑时 `state.json` 与批准台账一字不改。上限没提高又未带批准选项时，以类别 3 `RESUME_PLAN_FIX_ROUNDS_STILL_EXCEEDED` 拒绝，提示上述用法。
   - **情形 B（同基线非上报恢复）**：`halt_category` 不为 `1`/`2`、`main == origin/main == base_main_sha`、主工作区干净、步骤工作树干净且 `HEAD == origin/step-<slug> == prev_branch_anchor_sha`、无残留 `baton_check_%` 库 → 直接从停下的 `phase`（及 `subgoal_index`）继续；若从合入第 ② 段（`MERGE_STAGE_2`）续跑，`state.json` 中必须存在合法的 `pre_restart_pid`；若从合入第 ③ 段（`MERGE_STAGE_3`）续跑，步骤运行目录中必须存在 `08-pre-restart-db.json` 基线文件（缺失任一均按第 7 类立即停下）；
   - **情形 C（步骤已有提交期间 `origin/main` 前进，或工作树脏/锚点不符）**：不带 `--accept-rebuilt-branch` 时一律拒绝续跑，打印精确不一致项并保持 `HALTED_FOR_USER`（不自动重建）；当交互会话已按第 5.2 节 R14 规则从最新 `main` 新建分支并按原顺序逐个 `git cherry-pick` 重建步骤分支后，可用 `--resume latest --accept-rebuilt-branch` 由脚本按白名单逐提交核验 `git show <sha> | git patch-id --stable` 完全一致、提交标题与受保护路径合规后，原子同步 `base_main_sha` 与 `prev_branch_anchor_sha` 续跑（`DEC-20261231-01`）。
3. **放弃运行白名单核对（`--abandon`）**：
   - 必须持有单实例运行锁，提供非空 `--reason`，且目标运行状态必须为 `HALTED_FOR_USER`；
   - 若 `phase` 为 `MERGE_STAGE_2` 或 `MERGE_STAGE_3`，或 `verified_sha` 非空且已是 `origin/main` 祖先，一律以 `ABANDON_REFUSED_ALREADY_MERGED`（退出码 `20`）拒绝放弃。

---

## 7. 规矩与停下条件的逐条保障矩阵

### 7.1 已定规矩与外部审查调整项（R1–R17）的保障方式

| 编号与规矩 | 脚本机械保证 | 审查者核对 | 实施者遵守 |
|---|---|---|---|
| **1. 两阶段与不等逐步确认（R8、`DEC-20261228-01`）** | 状态机硬编码 `DRAFT_PLAN → REVIEW_PLAN(PASS) → GEN_IMPL_PROMPT → IMPLEMENT → VERIFY_SUITE → VERIFY_IMPL(PASS) → MERGE_STAGE_1..3`；方案轮次按步骤目录已有 `02-plan-r*.md` 最大编号 `+1` 机械推出、自动附上最大号审查文件且不覆盖任何已有文件；`DRAFT_PLAN` 后强制校验零提交与正式库零变化；所有 `PLAN_STEP`（含 `x.0`）核验通过直接合入，停在 `MILESTONE_GATE` | `REVIEW_PLAN` 首轮一次性审透全部章节（含子目标中间态 `R6` 测试可运行性，防挤牙膏式延迟暴露），严审方案（凡违反 `docs/process/decisions.md` 中针对本步决定的判为阻塞项；复审 `diff -u` 严拦改坏正确内容与漏列实质技术改动，仅改动清单追述更早历史旧文字的细微措辞偏差归 `NON_BLOCKING`）；`x.0` 步按审查规程专章做双向规范追溯与覆盖矩阵完整性把关 | 第一阶段只出方案不改仓库文件，先在 `/tmp/baton-draft-*/` 落盘草稿并跑通参考实现对齐、符号 `grep`、交付说明脚本预检与第 2 版起真实 `diff -u` 改动清单自检，严格照办 `docs/process/decisions.md`；第二阶段严格按获批方案实现 |
| **2. 每个子目标单独提交推送与分支落后处理（R14）** | 按 `subgoals` 逐轮调用，每轮后核对四项（工作区干净、本地头==远端头、新增提交恰好 1 个且带步骤号、原锚点是新头祖先）；期间 `origin/main` 前进立即停机，不自动变基；合入固定 `--ff-only` | `GEN_IMPL_PROMPT` 拆分原子子目标；`VERIFY_IMPL` 逐提交审查 `git show` 纯粹性 | 每个子目标单独 `git commit`（带步骤号）并立即 `git push`；修正轮追加新提交，严禁 `--amend` 或强推 |
| **3. 脚本全套验证与合入三段预期值推导（R2、R3、DEC-20261217-01）** | 在 `.worktrees/suite-<slug>` 亲自跑 `./bin/check.sh`、`baton_check_auto_<slug_u>` `@Tag("mysql")` 测试与 casecheck 全量核对，并核对本步交付说明 `docs/delivery/<步骤>.json` 存在且 `format`、`step` 精确相符，解析退出码与 Surefire 汇总行，失败直接进 `FIX_LOOP`；合入要求 `verified_sha == suite_sha == origin/step-<slug>`；`MERGE_STAGE_1` 持久化 `pre_restart_pid` 与 `08-pre-restart-db.json`，并在清理后逐项核对远端分支、三个工作树与本地分支已清空；`MERGE_STAGE_2` 强制读取 `pre_restart_pid` 核对重启后 PID 已更新；`MERGE_STAGE_3` 强制读取 `08-pre-restart-db.json`（缺失即停）并由脚本从 `main` 双口径推导全仓 casecheck 用例数、Java 已注册用例数与最大 Flyway V 号核对 | 读取 `VERIFY_SUITE` 日志后重点做参考实现对照、反例核查与逐行审查；新增迁移步在临时库实测输出 `declared_db_delta`（`REVIEW_PLAN` 不再预测预期值） | 实施者不执行合入、不碰 `main` |
| **4. 正式库整库校验和与只读备份（R4）** | 步骤开始时 `mysqldump --single-transaction baton` 只读备份至 `00-prod-backup.sql`；每次模型调用前后核对全部表 `COUNT(*) + CHECKSUM TABLE + flyway_schema_history` 最后一行完全相同；核对 `SHOW DATABASES LIKE 'baton_check_%'` 为空；`MERGE_STAGE_2` 迁移失败立停不修 | 临时 MySQL 实测只用 `baton_check_` 前缀库并在退出前删库确认；核查代码无直连正式库跑测试能力隐患 | MySQL 自测只用 `baton_check_` 临时库，用完删库并确认；绝不起连正式库的额外实例 |
| **5. 受保护路径白名单（R5）** | `git -c core.quotePath=false diff --name-status -M -z base_main_sha..HEAD` 按 NUL 解析（不认识的状态码或残缺记录判第 7 类停机，杜绝带引号非 ASCII 文件名绕过），拦截规范、计划、`AGENTS.md`、框架自身（永久不可放行）及 `TC-*.json`/`*.jsonl`/`*.tsv`/`docs/tests/tools/**`（仅队列 `allow_paths` 可放行） | 核对改动范围；发现既有受保护用例有误时一律判 `ESCALATE_USER`，严禁让实施者改期望 | 严禁触碰受保护路径；怀疑既有用例有误立即在回报中上报 |
| **6. 服务只由脚本启停（R6）** | 不检查提示词禁用词文字，统一由行为护栏把关：每次调用前确保 `8080` 在线并记下 `pid_8080`，调用后核对 `pid_8080` 未变且无任何其他遗留 Java 监听进程；脚本调 `./bin/restart.sh` 一律用 `start_new_session=True`，`MERGE_STAGE_2` 强制比对重启前后 PID 已变化 | 硬性红线由实施模板统一注入，生成的子目标提示词不必重复禁止事项；审查者只用 `lsof` 查看 `8080`，绝不执行 `restart.sh`，自启临时测试进程退出前必关 | 只用 `lsof` 查看 `8080`，绝不执行 `restart.sh`；自启临时测试进程退出前必关 |
| **7. 不改仓库比对口径与子进程环境（R7、R15）** | 只读阶段比较 `git for-each-ref refs/heads refs/tags` 与 `git ls-remote --heads origin`（不比 `refs/remotes`）；全部子进程注入 `BATON_AUTO_PIPELINE=1` 与 `PYTHONDONTWRITEBYTECODE=1`；`remind_requirement.py` 遇 `BATON_AUTO_PIPELINE=1` 直接输出 `{}` | 不做任何改变本地分支/标签/工作区或远端引用的操作 | 第一阶段不改任何文件或引用 |
| **8. 需求单由脚本建和回写及跨运行完成台账（R1）** | 开始 `PLAN_STEP` 前查 `completed-steps.jsonl`（已在 `origin/main` 上的步骤直接跳过不建单）；未完成步骤在 `PREFLIGHT` 从当前计划机械提取 `\| x.y \|` 唯一行建单（`auto-<run_id>-<step_id>`），在 `MERGE_STAGE_3` 只读核对通过后回写 `COMPLETED` 并以“写临时文件 + `fsync` + 追加”写入 `completed-steps.jsonl`；试运行不建单；模型是否私自建单/改单不靠文字扫描而**由正式库整库快照（含 `requirement` 表）行为护栏把关** | 硬性红线由实施模板统一注入，生成的子目标/方案提示词只写本步要做的事，不要求实施者调用 `req-cli.py` | 不调用 `req-cli.py` 建单或改单 |
| **9. 会话权限模板与禁 `rm -rf`（R10）** | 不碰全局 `settings.json`；每次调用传 `--settings scripts/auto_pipeline/settings/agy-autonomous-settings.json`（无 `"$schema"`，逐条枚举拦截 `rm` 递归/强制删除变体）；脚本自身不用 `rm -rf`，删临时目录断言 `/tmp/baton-` 前缀 | 提示词禁止 `rm -rf`；核查新增代码与脚本不含 `rm -rf` | 绝不调用 `rm -rf` |
| **10. 结构化结论双重校验与不粉饰太平（R9、R12）** | 传 `--json-schema` 并用标准库白名单校验器复核必填键、类型、枚举与无多余键；拦截 `PASS` 带 `BLOCKING` 或 `REVISE` 无 `BLOCKING` 的自相矛盾结论；把 `NON_BLOCKING` 自动汇总到 `observations.md` | 凡需修改之处一律标 `BLOCKING` 并判 `REVISE`，绝不“PASS 附修改建议”；非阻塞观察标 `NON_BLOCKING` | 按 `BLOCKING` 清单与 `fix_subgoals` 逐项彻底修复 |
| **11. 规范计划动态定位与全链路白名单（R16、R17）** | 按 `docs/meta-logic-v*.md` 与 `docs/implementation-plan-v*.md` 唯一匹配，不写死版本号；状态机、队列、结论、护栏一律白名单，未知值立即按第 7 类停下 | 文档与提示词不写死带版本号的规范/计划文件名 | 文档与代码不写死带版本号的规范/计划文件名 |
| **12. 回报真实性与页面步骤准则** | 进程状态只认当次 `ps`/`lsof`；机械校验角色回报含“与方案/提示不一致之处”小节 | 逐项核对实施者回报数字与实测一致；日常页面步骤核对目标 `G*`、区块 `B*` 与冒烟断言（不用截图） | 所有数字、哈希、进程号直接取自当次命令输出；页面可点击元素符合 `AGENTS.md` 第 4 节 |

### 7.2 7 类必须停下并通知用户的情况

一旦命中下表任一情况，调度脚本**立即执行统一停机动作**：
① 将精确停下原因、当前状态、现场锚点写入 `~/baton-runs/<run_id>/state.json`（`status = "HALTED_FOR_USER"`）与 `HALTED.md`，释放单实例运行锁；
② 调用 macOS 原生通知：
`osascript -e 'display notification "<步骤号与简要原因>" with title "Baton 自动推进已停下" subtitle "<停下类别>" sound name "Glass"'`；
③ 以非零退出码（门禁正常停驻用退出码 `10`，异常/护栏/上报停机用 `20`）立即退出进程，**绝不自行越过**。

| 必须停下并通知用户的情况 | 触发与识别方式（谁发现、脚本怎样拦截） |
|---|---|
| **1. 需要修改规范** | ① 审查者结构化输出 `needs_spec_change == true`；或 ② 受保护路径护栏检测到触碰 `docs/meta-logic-*.md`（实施前阶段停下需修改规范并合入 `main` 后 `--resume`，未合入报 `RESUME_ESCALATION_UNANSWERED`；实施及之后阶段停下需 `--abandon` 后重跑） |
| **2. 方案或实现中有需要产品取舍、或既有受保护用例疑似有误** | 审查者输出 `needs_product_decision == true` 或 `verdict == "ESCALATE_USER"`（实施前阶段将决定写入 `docs/process/decisions.md` 合入 `main` 后 `--resume`；实施及之后阶段先 `--abandon`、记录决定后再重新开始该步） |
| **3. 同一步骤修正轮数用完仍不通过** | 脚本计数器判定：`plan_fix_round >= 3`（只计 `REVISE`，不受上报续跑影响）后 `REVIEW_PLAN` 仍为 `REVISE`，或 `impl_fix_round >= 2` 后 `VERIFY_SUITE` / `VERIFY_IMPL` 仍未通过 |
| **4. 任何护栏失败、正式库迁移失败、分支落后 `main`、测试无法修好** | 脚本检测到：`origin/main` 已前进（R14）、四项提交推送核对不符、触碰受保护路径（R5）、只读阶段引用或工作区变化（R7）、正式库 `COUNT(*) + CHECKSUM TABLE` 快照变化（R4）、`8080` PID 变化或存在遗留 Java 监听进程（R6）、残留 `baton_check_%` 库、`MERGE_STAGE_1` 清理后远端分支/三个工作树/本地分支仍有残留、`MERGE_STAGE_2` 重启/迁移失败、`MERGE_STAGE_3` 核对不符 |
| **5. 远端 Git、认证或模型调用失败（重试耗尽后仍失败）** | 脚本对满足安全重试条件的 `agy -p` 瞬时网络/上游异常按 `(30s, 60s, 90s, 120s, 180s)` 延迟重试 5 次、其他常规异常按 `10s` 重试 1 次，或对远端 `git ls-remote / fetch / push` 按 `25s` 间隔连续重试 5 次后仍失败（`DEC-20261230-01`、`DEC-20261231-01`） |
| **6. 每个阶段结束时的里程碑验证与复盘（及前置用户决定门禁）** | 脚本推进到 `pipeline-queue.json` 中 `status == "OPEN"` 的 `USER_DECISION_GATE`（如 `gate-stage-2-retro`）或 `MILESTONE_GATE`（如 `milestone-3`） |
| **7. 状态无法判断的任何情况（含白名单未命中，R9、R16、R17）** | 规范/计划文件匹配数非 1、计划表格步骤行匹配数非 1、JSON Schema 白名单校验失败或含未知字段/未知枚举、结论自相矛盾（`PASS` 含 `BLOCKING` 或 `REVISE` 无 `BLOCKING`）、新增迁移步缺少 `declared_db_delta`、`git diff -z` 出现未知状态码或记录不完整、`state.json` 或队列出现未知阶段/状态/类型、`PREFLIGHT` 检测到远端已存在 `step-<slug>` 分支（`STEP_REMOTE_BRANCH_EXISTS`，不自动清理）、`MERGE_STAGE_2` 缺少 `pre_restart_pid`、`MERGE_STAGE_3` 缺少 `08-pre-restart-db.json`、跨运行完成台账 `completed-steps.jsonl` 含坏行/缺字段或记录的 `merged_sha` 不是 `origin/main` 祖先、在未结束的正式运行旁新开 `--run` 或 `--step`、对非 `HALTED_FOR_USER` 或已合入运行执行 `--abandon`（`ABANDON_REFUSED_ALREADY_MERGED`）、对 `ABANDONED` 运行执行 `--resume`、工作树半改动脏状态、断点续跑锚点不一致、未预期异常 |

---

## 8. 脚本在仓库中的位置与文件组成

```text
scripts/
  auto-pipeline.py                    # CLI 入口（支持 --dry-run-step <id>、--run、--step <id>、--resume <run_dir|latest> [--grant-plan-round <DEC_ID>] [--accept-rebuilt-branch]、--abandon <run_dir|latest> --reason "<原因>"、--status、--selftest）
  auto_pipeline/
    __init__.py
    config.py                         # 常量、模型标识、超时（1800s/3000s/5400s）与重试上限、规范与计划动态唯一查找、计划表格行提取、白名单枚举常量（含 ABANDONED）
    agy_runner.py                     # agy -p 子进程封装（进程组超时清理、BATON_AUTO_PIPELINE=1 与 PYTHONDONTWRITEBYTECODE=1、JSON 信封与标准库 Schema 子集白名单校验、结论自洽性校验、瞬时网络多级退避延迟重试与常规单次安全重试；不做提示词禁用词文字检查）
    guards.py                         # 机械护栏集（8080 存活与 start_new_session 重启、Java 监听进程守恒、main 锚定、PREFLIGHT 远端步骤分支残留检查、四项提交推送核对、只读引用快照、基于 -z NUL 分隔解析的受保护路径白名单与新增迁移检测、正式库 COUNT(*)+CHECKSUM TABLE 快照与 mysqldump 备份、baton_check_% 检查、Surefire 与 casecheck 输出解析、Java DefaultCapabilities 已注册用例组推导）
    worktrees.py                      # review-ro / dryrun-ro / step-<slug> / suite-<slug> / review-verify 工作树生命周期与 /tmp/baton-* 前缀断言安全清理（禁用 rm -rf）
    merger.py                         # VERIFY_SUITE 全套验证执行器与合入三段（快进合入与远端/工作树/本地分支清理结果逐项核对、基于 pre_restart_pid 的 start_new_session 重启进程更新核对、基于 08-pre-restart-db.json 与全仓/已注册双口径推导预期值的只读核对及需求单 COMPLETED 回写）
    prompts.py                        # 各阶段提示词组装器（动态注入规范/计划路径、必读清单、decisions.md 遵从与违规阻塞要求、最新审查意见附带、实施模板统一硬性边界；子目标提示词只写本子目标要做的事，不重复禁止事项）
    notifier.py                       # 单实例运行锁（ps 核验与残留锁接管）、未结束正式运行扫描拦截（ABANDONED 视为已结束）、跨运行完成台账 completed-steps.jsonl 读写校验、state.json（含 pre_restart_pid）原子持久化、observations.md 汇总、HALTED.md 与 ABANDONED.md 生成、osascript 桌面通知
    schemas/
      gen_plan_prompt.schema.json     # GEN_PLAN_PROMPT 结构化输出 Schema
      review_plan.schema.json         # REVIEW_PLAN 结构化输出 Schema（带 BLOCKING/NON_BLOCKING 分级，不含预测字段）
      gen_impl_prompt.schema.json     # GEN_IMPL_PROMPT 原子子目标数组 Schema
      verify_impl.schema.json         # VERIFY_IMPL 结构化输出 Schema（带 BLOCKING/NON_BLOCKING 分级与可选 declared_db_delta）
    settings/
      agy-autonomous-settings.json    # 会话权限配置模板（无 "$schema"，always-proceed + 逐条枚举拒绝 rm 递归/强制删除变体）
    tests/
      __init__.py
      fake_agy.py                     # 单元测试用假 agy 可执行脚本（不调真实模型）
      test_*.py                       # 覆盖全部护栏正反例、CHECKSUM TABLE、进程组超时、白名单拒绝、锁接管、状态机与合入器测试
.agents/
  hooks/
    remind_requirement.py             # 检测到 BATON_AUTO_PIPELINE=1 时直接输出 {}，交互会话行为不变
docs/
  design/
    auto-pipeline.md                  # 本方案文档
  process/
    review-checklist.md               # 独立审查规程全文（含 x.0 用例设计步专章、判定口径、受保护路径、里程碑页面走查做法）
    pipeline-queue.json               # 有序步骤与门禁队列（当前续排至 milestone-5）
    decisions.md                      # 用户拍板决定记录（阶段 2 C 部分指向 stage-2.md 第 4 节单一真源）
```

---

## 9. 试运行、自检与正式运行启动门禁

### 9.1 只读自检（`--selftest`）与只读试运行（`--dry-run-step`）

1. **只读自检**：`python3 scripts/auto-pipeline.py --selftest`
   - 核对 `agy --version` 与主备模型标识；用 `agy-autonomous-settings.json` 实测一次无头调用确认递归强制删除命令被工具层拒绝；核对 `8080` 唯一 Java 进程与 `GET /api/health` 返回 `200`；核对 `main == origin/main`、无 `baton_check_%` 残留、正式库整库快照可读；核对当前 `main` 上 casecheck 全量核对通过，且 Java 已注册用例总数（`1..casecheck 全仓总数`）等于 `GET /api/workbench/tree` 根节点用例数；发送一条 `osascript` 测试通知；记录本机 `gh` 可用状态；验证运行目录可写及单实例锁获取与释放。
2. **只读试运行**（在框架通过本阶段外部审查之后单独发起）：`python3 scripts/auto-pipeline.py --dry-run-step 3.0`
   - 仅走 `PREFLIGHT（只读模式，不建需求单、不备份、不建步骤分支） → GEN_PLAN_PROMPT → DRAFT_PLAN → REVIEW_PLAN → DRY_RUN_DONE`；
   - 结束后脚本机械断言：`git for-each-ref refs/heads refs/tags` 与 `git ls-remote --heads origin` 零变化、工作区干净、正式库包括 `requirement` 表在内的全部表 `COUNT(*)` 与 `CHECKSUM TABLE` 与启动前逐字完全相同。

### 9.2 正式运行的前置门禁与常用命令

1. **前置门禁**：`docs/process/pipeline-queue.json` 第 1 项固定为 `gate-stage-2-retro`（`USER_DECISION_GATE`，初始 `status: "OPEN"`）。尽管阶段 2 复盘 C 部分结论已写入 `docs/milestones/stage-2.md` 并合入 `main`，仍须等本自动推进框架本身经外部审查合入 `main` 后，再将该门禁改为 `"RESOLVED"` 启动正式推进。
2. **常用命令**（控制台输出只作参考，状态一律以 `python3 scripts/auto-pipeline.py --status` 和 `~/baton-runs/latest/` 下的文件为准；`--run`、`--step`、`--resume` 在前台直接运行仍然可以，但会被 Antigravity 重启打断，因此推荐用 `nohup` 启动）：
   - 环境只读自检：`python3 scripts/auto-pipeline.py --selftest`
   - 单步只读试运行（到 `REVIEW_PLAN` 止）：`python3 scripts/auto-pipeline.py --dry-run-step 3.0`
   - 正式按队列自动推进（推荐 `nohup` 启动）：
     ```bash
     mkdir -p ~/baton-launch
     nohup /bin/sh -c 'caffeinate -i python3 scripts/auto-pipeline.py --run; echo "PIPELINE_EXIT=$?"' \
       > ~/baton-launch/$(date +%Y%m%d-%H%M%S)-run.log 2>&1 < /dev/null &
     echo "LAUNCHED_PID=$!"
     ```
   - 正式运行指定单步（以 `2.11` 为例，推荐 `nohup` 启动）：
     ```bash
     mkdir -p ~/baton-launch
     nohup /bin/sh -c 'caffeinate -i python3 scripts/auto-pipeline.py --step 2.11; echo "PIPELINE_EXIT=$?"' \
       > ~/baton-launch/$(date +%Y%m%d-%H%M%S)-step-2.11.log 2>&1 < /dev/null &
     echo "LAUNCHED_PID=$!"
     ```
   - 查看当前运行或停机状态：`python3 scripts/auto-pipeline.py --status`
   - 中断或排障后从断点续跑（先跑 `--status` 确认，推荐 `nohup` 启动）：
     ```bash
     mkdir -p ~/baton-launch
     nohup /bin/sh -c 'caffeinate -i python3 scripts/auto-pipeline.py --resume latest; echo "PIPELINE_EXIT=$?"' \
       > ~/baton-launch/$(date +%Y%m%d-%H%M%S)-resume.log 2>&1 < /dev/null &
     echo "LAUNCHED_PID=$!"
     ```
   - 方案修订轮数用完、用户决定多给一轮时：先把写明步骤编号与运行号的批准决定合入 `main`，再按上面的方式启动，命令改为 `--resume latest --grant-plan-round <决定编号>`（第 6.4 节）。
   - 放弃未合入的停机运行（如实施阶段上报后放弃重开）：`python3 scripts/auto-pipeline.py --abandon <运行目录|latest> --reason "<原因>"`
