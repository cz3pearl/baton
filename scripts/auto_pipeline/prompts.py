#!/usr/bin/env python3
"""各阶段提示词组装器：动态注入规范与计划路径、必读文件清单、硬性边界（R1/R5/R6/R12/R16）。"""

from __future__ import annotations

import json
import pathlib
from typing import Dict, List, Optional, Sequence

from .config import CASECHECK_CMD, DELIVERY_NOTE_FORMAT, PlanStepInfo, delivery_note_rel, step_slug

FULL_CASECHECK_STR = " ".join(CASECHECK_CMD)


def _common_hard_boundaries_reviewer(run_id: str, step_slug_val: str, port_8080: int) -> str:
    return (
        "## 硬性边界（调度脚本将在你退出后按白名单做机械校验，违反任一条立即停机）\n"
        f"1. 你是只读独立审查角色：严禁修改、新建或删除任何仓库工作树内的文件；严禁执行 `git commit`、`git push`、`git checkout`、`git reset` 等改变本地分支/标签或远端引用的命令；编写临时核对脚本只能在 `/tmp/baton-review-{run_id}-{step_slug_val}/` 下进行。\n"
        f"2. 需求单由调度脚本统一建单与回写：**严禁调用 `scripts/req-cli.py`**，且你生成的任何提示词中也**严禁要求实施者调用 `req-cli.py`**。\n"
        f"3. `{port_8080}` 正式服务只由调度脚本启停：**严禁执行 `./bin/restart.sh`、`./bin/start.sh`、`./bin/stop.sh`**（你只能用 `lsof -nP -iTCP:{port_8080} -sTCP:LISTEN` 只读查看状态），且你生成的提示词中也严禁让实施者启停 `{port_8080}` 服务；若核验中临时启动过其他端口的测试实例，退出前必须全部关闭，不得遗留任何 Java 监听进程。\n"
        f"4. 严禁向 `{port_8080}` 正式服务的任何写接口发请求，严禁对正式库 `baton` 执行任何写 SQL，严禁启动连接正式库 `baton` 的额外服务实例，严禁调用任何浏览器或 MCP 工具。\n"
        "5. MySQL 实测一律使用 `baton_check_` 开头的独立临时库，验证结束后必须 `DROP DATABASE` 并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认输出为空。\n"
        "6. 严禁使用递归强制删除 shell 命令（如 `rm` 带 `-r`/`-f` 组合）。\n"
    )


def _common_must_read_block(
    repo_root: pathlib.Path,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    include_checklist: bool,
) -> str:
    milestone_files = sorted((repo_root / "docs" / "milestones").glob("stage-*.md"))
    if not milestone_files:
        milestone_files = [repo_root / "docs" / "milestones" / "stage-2.md"]
    milestone_refs = "、".join(f"`{p}`（第 4 节 C 部分结论）" for p in milestone_files)
    lines = [
        "## 必读文件清单（严禁读取 `docs/draft/` 作为依据）",
        f"- `{repo_root}/AGENTS.md`（全文）",
        f"- 当前实施计划 `{repo_root}/{plan_rel}`（总览、步骤 `{step_info.step_id}` 所在阶段、第五节、第六节、第八节）",
        f"  - 本步计划行原文：`{step_info.raw_row}`",
        f"- `AGENTS.md` 第 5 节指定的规范文件 `{repo_root}/{spec_rel}`（版本说明，以及本步涉及章节：`{step_info.spec_section}`）",
        f"- {milestone_refs}与 `{repo_root}/docs/process/decisions.md`",
        f"- `{repo_root}/docs/tests/README.md`（含 casecheck 全量核对完整命令：`{FULL_CASECHECK_STR}`）",
        f"- `{repo_root}/docs/design/build-progress.md`（交付说明格式；本步必须写 `{delivery_note_rel(step_info.step_id)}`）",
    ]
    if include_checklist:
        lines.append(f"- `{repo_root}/docs/process/review-checklist.md`（全文逐章对照）")
    return "\n".join(lines) + "\n"


def build_gen_plan_prompt(
    *,
    repo_root: pathlib.Path,
    run_id: str,
    step_slug_val: str,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    allow_paths: Sequence[str],
    dry_run: bool,
    port_8080: int = 8080,
) -> str:
    allow_json = json.dumps(list(allow_paths), ensure_ascii=False)
    mode_note = "（本次为 `--dry-run-step` 只读试运行）" if dry_run else ""
    return (
        f"你是 Baton 自动推进框架中的独立审查者{mode_note}。\n"
        f"当前任务：为计划第 `{step_info.step_id}` 步生成给实施者（`gemini-4-carbon-high`）的第一阶段（只读出方案）提示词。\n\n"
        + _common_hard_boundaries_reviewer(run_id, step_slug_val, port_8080)
        + "\n"
        + _common_must_read_block(repo_root, spec_rel, plan_rel, step_info, include_checklist=True)
        + f"\n## 本步受保护路径放行白名单（`allow_paths`）\n`{allow_json}`\n\n"
        "## 执行要求\n"
        f"1. 先用 `lsof -nP -iTCP:{port_8080} -sTCP:LISTEN` 只读确认正式服务在线（未在线不要自行启动，直接输出 `verdict=\"ESCALATE_USER\"`）。\n"
        "2. 通读上述必读文件及本步涉及的现有代码与设计文档（如 `docs/design/` 下对应文档），梳理本步边界、已有可复用入口、验收标准与禁止事项。\n"
        "3. **严格收紧 `ESCALATE_USER` 硬阻断边界与价值观驱动自主裁决（`DEC-20261229-02`）**：\n"
        "   - **仅限三类真硬阻断允许上报**：仅当 ① 正式服务未在线；② 规范文件本身存在自相矛盾或真语义缺漏，**不修改规范文件就无法合法实现**（置 `needs_spec_change=true`）；③ 本步 `allow_paths` 未放行的**既有受保护测试用例（`TC-*.json`）存在与当前规范硬冲突的错误期望**，不改该受保护用例必然导致 `VERIFY_SUITE` 死锁失败（置 `needs_product_decision=true`）时，才允许输出 `verdict=\"ESCALATE_USER\"` 并在 `escalation_reason` 中给出精确证据。\n"
        "   - **非硬阻断取舍严禁停机等拍板**：凡不触犯上述硬阻断的设计、接口契约、库表列细节、跨步过渡衔接、错误码命名、页面布局与交互细节等“两种或多种做法都说得通”的取舍，**严禁置 `needs_product_decision=true` 或输出 `ESCALATE_USER`**！你必须对照**项目价值观**（规范零章设计原则 1–12 条与第六章 AI 调用原则）及**五项工程核心价值观**自主裁决出唯一最优做法，直接写进 `plan_prompt_markdown` 并输出 `verdict=\"READY\"`：\n"
        "     ① **可靠（有界终止与无活锁/死锁）**：循环、重试、回查、续问与依赖级联必须有严格单调收敛上界，杜绝状态振荡活锁或跨步校验死锁；\n"
        "     ② **可信（三值认识论保真与防静默污染）**：严格区分已证实事实、待解未知（`待引导`/`暂缺`）与确定失败（`受阻`），出处忠实溯源，严禁静默猜测、吞错、全子树广播串味或将未证实状态伪造为“已确认”；\n"
        "     ③ **显式状态门卫（非法状态不可表达与防并发覆盖）**：状态流转单一明确，业务写接口共用模块公平锁、禁传测试专用键、必带确认依据（如 `expected_current`）行锁比对防 `409` 并发覆盖，未实现特性前置整单回滚；\n"
        "     ④ **确定与正交（机械确定性优先、局部性与单一机制复用）**：能由代码机械判定的绝不交 AI 猜测；严守“只传参，不共享”、最小必要上下文与 `ai_cache` 局部性；数据有误只作废并重新生成、绝不原地涂改；正交复用既有单一机制而非特设旁路；\n"
        "     ⑤ **可维护（单一真源与同构架构延续）**：能力契约、参考实现、Java 内核与页面保持单一真源及四层校验同源；HTTP 接口、库表迁移与页面交互延续前序阶段已验证的同构模式（如 `#executions` 同页演进、`TypeLibraryLock` 公平锁、标准错误信封）。\n"
        "4. 无上述硬阻断时输出 `verdict=\"READY\"`，在 `plan_prompt_markdown` 中写出完整、清晰的第一阶段方案提示词：\n"
        "   - 要求实施者只读调研现有代码与规范，复述本步做什么、不做什么，给出模块/类/接口/测试与反例测试方案（凡你按第 3 条自主裁决的设计与产品取舍，直接在提示词中作为明确口径写清，不留两可分支）；\n"
        "   - 硬性红线由实施模板统一注入，子目标提示词（及方案提示词）只写本子目标要做的事，不必重复禁止事项；\n"
        "   - 若本步已有已封板的参考实现（`docs/tests/tools/reference_*.py`）与 `docs/tests/README.md` 能力契约，必须要求实施者动笔前逐函数对齐输入键、第 0–3 层检查顺序、状态流转与错误码白名单，严禁脱离参考实现脑补协议字段（`DEC-20261228-01`）；若本步为 `x.0` 用例设计步（需扩展共享 `docs/tests/tools/reference_*.py`），必须要求实施者交叉核对全部既有已注册 `TC-*.json` 用例与 Java 实现，确保共享参考实现扩展对既有已注册用例保持 100% 回归兼容（`casecheck` 与 `mvn test` 双绿）；\n"
        "   - 跨子目标 `R6` 中间态约定：当新能力在前面子目标注册进 `DefaultCapabilities`、而交付说明 `docs/delivery/<步骤>.json` 排在最后一个子目标时，中间子目标因真实仓库 `R6` 尚未闭环会导致默认 `mvn test` 中的 `RealRepositoryDeliveryTest` 与 `ProgressControllerTests` 同时暂时失败——要求方案显式写明中间子目标用 `mvn -f server/pom.xml test -Dtest='!RealRepositoryDeliveryTest,!ProgressControllerTests'` 验证其余测试全绿（或将 `DefaultCapabilities` 注册入口挂载与交付说明同放最后子目标），最后子目标提交交付说明后跑完整无过滤 `mvn -f server/pom.xml test`（`DEC-20261228-01`）；\n"
        "   - 不要求实施者在方案中写行号或带行号的链接；引用仓库中的文件一律写文件路径加类名、方法名、字段名或章节标题（`DEC-20261221-03`）；\n"
        "   - 不写死带版本号的规范或计划文件名；涉及 casecheck 全量核对一律写完整命令：\n"
        f"     `{FULL_CASECHECK_STR}`\n"
        "   - 回报末尾必须包含“与提示不一致之处”一节（无则写“无”）。\n"
    )


def build_draft_plan_prompt(
    *,
    repo_root: pathlib.Path,
    worktree_dir: pathlib.Path,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    plan_prompt_md: str,
    plan_round: int,
    prev_review_md: Optional[str],
    prev_review_round: Optional[int] = None,
    gen_impl_escalation_reason: Optional[str] = None,
    prev_plan_path: Optional[pathlib.Path] = None,
    prev_plan_round: Optional[int] = None,
    allow_paths: Sequence[str],
    dry_run: bool,
    port_8080: int = 8080,
    run_id: str = "",
    step_slug_val: str = "",
) -> str:
    allow_json = json.dumps(list(allow_paths), ensure_ascii=False)
    slug_eff = step_slug_val or step_slug(step_info.step_id)
    tmp_draft_dir = f"/tmp/baton-draft-{run_id}-{slug_eff}" if run_id else f"/tmp/baton-draft-{slug_eff}"
    prev_plan_block = ""
    if prev_plan_path is not None:
        pp_label = prev_plan_round if prev_plan_round is not None else max(1, plan_round - 1)
        prev_plan_block = (
            f"\n## 上一版方案（第 {pp_label} 版）：`{prev_plan_path}`\n\n"
            "本轮在上一版上修订，不重写（审查者会逐段对照两版）：\n"
            "1. 先完整读取上一版方案，以它为底稿。\n"
            "2. 只修改下方审查意见（或上报原因）要求修改的地方，以及因此必须连带修改的地方；其余章节、表格和条目一律原样保留，不删减、不改写、不调整顺序。\n"
            f"3. 输出修订后的**完整**方案：调度脚本把你的输出原样存为第 {plan_round} 版，没有改动的部分也必须完整写出。\n"
            "4. 方案开头增加 `## 本版改动清单` 一节：逐条列出每一处改动的位置、改了什么、对应哪一条审查意见（写明意见标题）；连带修改也要列出，并写明由哪条意见引起。清单之外不得有任何改动。\n"
            f"5. **强制基于真实 `diff -u` 生成清单（`DEC-20261228-01`）**：先以 `{prev_plan_path}` 为底稿在 `{tmp_draft_dir}/plan-draft.md` 完成编辑，**亲自运行 `diff -u {prev_plan_path} {tmp_draft_dir}/plan-draft.md`**，清理任何无意改动，逐个 diff hunk 对照核实 `## 本版改动清单` 完整覆盖本版相对第 {pp_label} 版的全部改动且引述准确后，再原样输出 `plan-draft.md` 全文（严禁未跑 `diff -u` 凭记忆流式手写清单）。\n"
        )
    rev_block = ""
    if prev_review_md:
        rev_label = prev_review_round if prev_review_round is not None else max(1, plan_round - 1)
        rev_block = (
            f"\n## 上一轮（第 {rev_label} 轮）方案审查意见（必须逐条正面回应并落实到修订后的完整方案中）\n\n"
            f"{prev_review_md}\n"
        )
    gen_impl_esc_block = ""
    if gen_impl_escalation_reason:
        gen_impl_esc_block = (
            "\n## 上一轮生成实施提示阶段（`GEN_IMPL_PROMPT`）触发上报的原因（必须按新决定或新规范在修订方案中正面解决）\n\n"
            f"{gen_impl_escalation_reason}\n"
        )
    mode_tag = "只读试运行模式" if dry_run else "第一阶段（只出方案，不改文件）"
    return (
        f"你是 Baton 自动推进框架中的实施者，当前处于步骤 `{step_info.step_id}` 的{mode_tag}（第 `{plan_round}` 轮方案）。\n"
        f"当前工作目录：`{worktree_dir}`。\n\n"
        "## 第一阶段硬性红线（脚本将在你返回后机械校验，违反任一条立即停机）\n"
        f"1. 本阶段**只产出完整设计方案正文**，严禁修改、新建或删除仓库工作树内的任何文件，严禁执行 `git commit`、`git push` 或切换分支（方案草稿与只读自检脚本仅允许写在仓库外的 `{tmp_draft_dir}/` 下）。\n"
        f"2. **严禁调用 `scripts/req-cli.py`**（需求单由调度脚本统一管理）；**严禁执行 `./bin/restart.sh`、`start.sh`、`stop.sh`**（只允许用 `lsof -nP -iTCP:{port_8080} -sTCP:LISTEN` 只读检查）；严禁向 `{port_8080}` 发送任何写请求或操作正式库 `baton`；严禁调用浏览器或 MCP 工具；严禁留存任何自启的临时 Java 监听进程；严禁使用递归强制删除命令。\n"
        f"3. 本步 `allow_paths` 白名单为 `{allow_json}`；方案不得设计对未放行受保护路径的修改，也不得写死带版本号的规范/计划文件名。\n"
        "4. 回报中的所有文件名、哈希、行号、计数必须直接取自你本次只读命令的真实输出，末尾必须包含 `## 与提示不一致之处` 一节（无则写“无”）。\n"
        "5. `docs/process/decisions.md` 中凡是针对本步的决定，必须照办；审查时，凡违反这些决定的，判为阻塞项。\n"
        "6. 方案引用仓库中的文件时，写文件路径加类名、方法名、字段名或章节标题，**不写行号，也不写带行号的链接**（如 `#L12-L30`）。行号随代码变动而失效，出现即判阻塞（`DEC-20261221-03`）；只有“本版改动清单”引述被删去的旧写法时例外。方案提示词若要求写行号，以本条为准。\n\n"
        + _common_must_read_block(repo_root, spec_rel, plan_rel, step_info, include_checklist=False)
        + "\n## 输出前强制落盘与只读机械自检（严禁流式盲写直出，`DEC-20261228-01`）\n"
        f"在输出最终方案回复前，你必须先把方案草稿写到 `{tmp_draft_dir}/plan-draft.md`，并在 `{tmp_draft_dir}/` 下运行只读脚本逐项核实以下内容（全部通过后再将 `plan-draft.md` 原样作为最终回复输出）：\n"
        "1. **参考实现逐函数对齐**：凡本步已有 `docs/tests/tools/reference_*.py` 与 `docs/tests/README.md` 契约的，动笔前必须完整通读对应参考实现函数，逐函数核对输入键、第 0–3 层检查顺序、状态流转与错误码白名单，严禁脱离参考实现自行脑补协议字段或错误码；若本步为 `x.0` 用例设计步（扩展共享 `docs/tests/tools/reference_*.py`），须交叉核对全部既有已注册 `TC-*.json` 用例组，确保既有已注册用例期望零改动且与 Java 侧 100% 回归兼容。\n"
        "2. **仓库路径、符号与参数 `grep` 实测**：方案中引用的所有既有文件路径、Java 类名/方法名/枚举常量、`server/pom.xml` 系统属性名（如 `baton.mysql.test.url`），均须在当前工作树中实测存在，严禁凭记忆拼写。\n"
        f"3. **交付说明草案与跨子目标 `R6` 口径预检**：若方案含 `{delivery_note_rel(step_info.step_id)}` 草案，须用 Python 脚本按 `docs/design/build-progress.md`（`{DELIVERY_NOTE_FORMAT}`）校验必填键、白名单键与各字段字数上限；且当新能力在前面子目标注册进 `DefaultCapabilities`、而交付说明排在最后一个子目标时，中间子目标因真实仓库 `R6` 未闭环会导致默认 `mvn test` 中的 `RealRepositoryDeliveryTest` 与 `ProgressControllerTests` 同时暂时失败——方案须显式写明中间子目标用 `mvn -f server/pom.xml test -Dtest='!RealRepositoryDeliveryTest,!ProgressControllerTests'` 验证其余测试全绿（或将 `DefaultCapabilities` 注册挂载与交付说明同放最后子目标），最后子目标提交交付说明后跑完整无过滤 `mvn -f server/pom.xml test`。\n"
        + "\n## 本步方案任务说明\n\n"
        + plan_prompt_md
        + "\n"
        + prev_plan_block
        + rev_block
        + gen_impl_esc_block
    )


def build_review_plan_prompt(
    *,
    repo_root: pathlib.Path,
    run_id: str,
    step_slug_val: str,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    plan_prompt_path: pathlib.Path,
    draft_plan_path: pathlib.Path,
    plan_round: int,
    allow_paths: Sequence[str],
    base_main_sha: Optional[str] = None,
    prev_plan_path: Optional[pathlib.Path] = None,
    prev_review_path: Optional[pathlib.Path] = None,
    prev_round: Optional[int] = None,
    port_8080: int = 8080,
) -> str:
    allow_json = json.dumps(list(allow_paths), ensure_ascii=False)
    prev_materials = ""
    recheck_block = ""
    if prev_plan_path is not None and prev_review_path is not None:
        k = prev_round if prev_round is not None else max(1, plan_round - 1)
        prev_materials = (
            f"- 上一版方案（第 `{k}` 版）：`{prev_plan_path}`\n"
            f"- 上一轮审查意见（第 `{k}` 轮）：`{prev_review_path}`\n"
        )
        recheck_block = (
            f"\n## 复审（第 `{plan_round}` 轮；先做这三项，再按下一节全面审查）\n"
            "1. **上轮阻塞项落实情况**：逐条核对上一轮审查意见中的每个阻塞项。`review_markdown` 中单列一节“上轮阻塞项落实情况”，逐条写明已落实或未落实及依据；未落实的列为 `BLOCKING`。\n"
            f"2. **对照两版**：用 `diff -u` 比较上一版与本版。把上一版原本正确的技术内容改错或删掉、或本版相对上一版有实质性正文技术改动未列入本版开头的“本版改动清单”的，列为 `BLOCKING`；若当前版方案正文技术内容完全正确，仅改动清单自身在追述更早历史版次时的旧文字引述或措辞有细微出入，列为 `NON_BLOCKING`，不得仅因此判 `REVISE` 空耗修订轮次（`DEC-20261228-01`）。核对用的临时文件只能写在 `/tmp/baton-review-{run_id}-{step_slug_val}/` 下。\n"
            "3. **全面审查**：然后照常审查整份方案，没有改动的部分也不放过。\n"
        )
    baseline_block = ""
    if base_main_sha:
        baseline_block = (
            f"- 当前只读审查工作树基线（`origin/main`）：`{base_main_sha}`\n"
            f"  - 基线快进兼容说明：当前只读审查工作树位于 `{base_main_sha}`；若待审方案是在实施前停机续跑前基于更早的 `main` 祖先提交起草的（`git merge-base --is-ancestor <方案内基线> {base_main_sha}` 为真），请用 `git diff --name-status <方案内基线>..{base_main_sha}` 核对该快进区间是否触碰本步涉及的业务/测试文件——若仅涉及自动推进框架等无关文件，不得仅因方案记录的旧基线 SHA 与当前 `HEAD` 不同（或旧基线 `.worktrees/step-{step_slug_val}` 在续跑同步基线时已被清理，核对源码请直接在当前只读审查工作树按相对路径读取）而判 `BLOCKING`。\n"
        )
    return (
        f"你是 Baton 自动推进框架中的独立审查者，当前审查步骤 `{step_info.step_id}` 的第 `{plan_round}` 轮方案。\n\n"
        + _common_hard_boundaries_reviewer(run_id, step_slug_val, port_8080)
        + "\n"
        + _common_must_read_block(repo_root, spec_rel, plan_rel, step_info, include_checklist=True)
        + "\n## 待审材料\n"
        f"- 方案提示词：`{plan_prompt_path}`\n"
        f"- 实施者提交的第 `{plan_round}` 轮方案：`{draft_plan_path}`\n"
        + prev_materials
        + f"- 本步受保护路径放行白名单 `allow_paths`：`{allow_json}`\n"
        + baseline_block
        + recheck_block
        + "\n"
        "## 审查与结构化输出要求（严守 R9、R12，不粉饰太平）\n"
        "1. **全章一次性穷尽核查（严禁挤牙膏式跨轮次延迟暴露，`DEC-20261228-01`）**：从首轮审查起，必须一次性审透方案全部章节（从第一章范围复述直至最后一章子目标拆分与每步验证命令）：对照规范、`review-checklist.md`（若为 `x.0` 步须重点对照第二章“用例设计步骤（x.0）”全部 6 项）、参考实现 `reference_*.py` 及现有代码，逐项实测核查方案边界、既有符号/属性存在性、分层同源、并发/事务安全、错误码全表、受保护路径合规性、反例测试覆盖、交付说明草案 `R1`–`R8` 合规性，以及每个子目标中间态测试命令在当前 `server/pom.xml` 下的真实可运行性（注意：前面子目标注册新能力、最后子目标才提交 `docs/delivery/<步骤>.json` 时，中间态 `R6` 会同时令默认 `mvn test` 中的 `RealRepositoryDeliveryTest` 与 `ProgressControllerTests` 暂时失败，显式排除这两个类或将 `DefaultCapabilities` 挂载与交付说明同放最后子目标均为合规做法）。\n"
        "2. 每条发现必须标注 `severity`（`BLOCKING` 或 `NON_BLOCKING`）：\n"
        "   - **凡方案中存在任何需要修改或补齐之处，一律标为 `BLOCKING` 并输出 `verdict=\"REVISE\"`；严禁“判 `PASS` 但附修改建议”**（`PASS` 含 `BLOCKING` 或 `REVISE` 无 `BLOCKING` 会被脚本判为自相矛盾直接停机）。\n"
        "   - **严格收紧 `ESCALATE_USER` 硬阻断边界（`DEC-20261229-02`）**：仅当不修改规范文件就无法合法实现（置 `needs_spec_change=true`），或未在 `allow_paths` 放行的既有受保护 `TC-*.json` 用例存在与规范硬冲突的错误期望必然导致 `VERIFY_SUITE` 死锁（置 `needs_product_decision=true`）时，才输出 `verdict=\"ESCALATE_USER\"`；凡普通设计/接口/库表/页面取舍，**严禁以“存在另一种可行做法需用户拍板”为由判 `ESCALATE_USER`**——方案只要符合规范、`decisions.md`、`plan_prompt_markdown` 及五项工程价值观（可靠有界终止、可信认识论保真、显式状态门卫防并发 `409`、机械确定与正交局部性、单一真源与同构架构）即予认可，若违背上述规范、决定或价值观导致缺陷则直接标 `BLOCKING` 判 `REVISE`。\n"
        "   - 全部合格无阻塞项时输出 `verdict=\"PASS\"`（不需要预测合入后的表行数或验证台总用例数，合入核对预期值由调度脚本机械推导）。\n"
        "3. `review_markdown` 末尾必须包含 `## 与提示不一致之处` 一节（无则写“无”）。\n"
        "4. `docs/process/decisions.md` 中凡是针对本步的决定，必须照办；审查时，凡违反这些决定的，判为阻塞项。\n"
        "5. 方案引用仓库中的文件时，只能写文件路径加类名、方法名、字段名或章节标题：出现行号或带行号的链接（如 `#L12-L30`）的，判为阻塞（“本版改动清单”引述被删去的旧写法时除外）；"
        "核对引用时，只核对所引文件、符号或章节确实存在、内容与方案的描述相符（`DEC-20261221-03`）。\n"
    )


def build_gen_impl_prompt(
    *,
    repo_root: pathlib.Path,
    run_id: str,
    step_slug_val: str,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    approved_plan_path: pathlib.Path,
    approved_review_path: pathlib.Path,
    allow_paths: Sequence[str],
    port_8080: int = 8080,
) -> str:
    allow_json = json.dumps(list(allow_paths), ensure_ascii=False)
    return (
        f"你是 Baton 自动推进框架中的独立审查者。步骤 `{step_info.step_id}` 的方案已审查通过，现在请将其拆分为第二阶段实施的有序原子子目标列表 `subgoals`。\n\n"
        + _common_hard_boundaries_reviewer(run_id, step_slug_val, port_8080)
        + "\n"
        + _common_must_read_block(repo_root, spec_rel, plan_rel, step_info, include_checklist=True)
        + "\n## 已获批方案与审查结论\n"
        f"- 获批方案：`{approved_plan_path}`\n"
        f"- 审查通过记录：`{approved_review_path}`\n"
        f"- 本步 `allow_paths` 白名单：`{allow_json}`\n\n"
        "## 拆分规则\n"
        "1. 每个需要**独立提交并立即推送**的子目标占 `subgoals` 数组中的 1 项（例如先提交参考实现/新用例，再提交 Java 实现，应拆为 2 项；单次原子实现可为 1 项）。\n"
        "2. 每个子目标的 `prompt_markdown` 必须明确写清：\n"
        f"   - 该子目标只做什么、改哪些文件、提交说明必须包含步骤号 `{step_info.step_id}`，完成后立即 `git push -u origin step-{step_slug_val}`；\n"
        "   - 硬性红线由实施模板统一注入，子目标提示词只写本子目标要做的事，不必重复禁止事项；\n"
        f"   - 提交前在步骤工作树执行必要测试及 `{FULL_CASECHECK_STR}`，回报末尾包含 `## 与方案不一致之处` 一节。\n"
        f"3. 最后一个子目标必须写入本步交付说明 `{delivery_note_rel(step_info.step_id)}`（`format` 为 `{DELIVERY_NOTE_FORMAT}`，`step` 为 `{step_info.step_id}`，其余写法见 `docs/design/build-progress.md`）；本步若改变了已有功能的试法，同一子目标一并更新受影响步骤的交付说明。若前面子目标已向 `DefaultCapabilities` 注册新能力，须在该中间子目标提示词写明用 `mvn -f server/pom.xml test -Dtest='!RealRepositoryDeliveryTest,!ProgressControllerTests'` 跳过尚未闭环 `R6` 的两个真实仓库进度核对测试类，并在最后一个子目标写完交付说明后运行完整无过滤的 `mvn -f server/pom.xml test`（`DEC-20261228-01`）。`VERIFY_SUITE` 会机械核对该文件，缺失或 `format`、`step` 不符即判失败。\n"
        "4. 遵循 `DEC-20261229-02`：获批方案的子目标拆分与实施细节直接输出 `verdict=\"READY\"`；除正式服务离线、不改规范无法实现（`needs_spec_change=true`）或既有未放行受保护用例硬冲突死锁（`needs_product_decision=true`）三类真硬阻断外，严禁在 `GEN_IMPL_PROMPT` 输出 `ESCALATE_USER`。\n"
    )


def build_implement_subgoal_prompt(
    *,
    repo_root: pathlib.Path,
    step_wt: pathlib.Path,
    branch_name: str,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    approved_plan_path: pathlib.Path,
    approved_review_path: pathlib.Path,
    subgoal_index: int,
    subgoal_total: int,
    subgoal_obj: Dict[str, str],
    allow_paths: Sequence[str],
    port_8080: int = 8080,
) -> str:
    allow_json = json.dumps(list(allow_paths), ensure_ascii=False)
    return (
        f"你是 Baton 自动推进框架中的实施者，正在执行步骤 `{step_info.step_id}` 的实施子目标 `{subgoal_index + 1}/{subgoal_total}`（`{subgoal_obj['id']}`：{subgoal_obj['title']}）。\n"
        f"当前工作目录：`{step_wt}`（分支：`{branch_name}`）。\n\n"
        "## 第二阶段实施硬性红线（脚本将在你退出后逐项机械校验）\n"
        f"1. 本轮调用结束时必须在分支 `{branch_name}` 上**恰好新增 1 个提交**（提交说明首行必须包含步骤号 `{step_info.step_id}`），并立即执行 `git push -u origin {branch_name}`；退出时工作区 `git status --porcelain` 必须为空，本地 `HEAD == origin/{branch_name}`，且严禁 `--amend` 或 `--force`。\n"
        "2. 严禁切换或触碰 `main` 分支，严禁推送 `main`。\n"
        f"3. 受保护路径白名单：本步 `allow_paths` 为 `{allow_json}`。严禁新增、修改、删除或重命名规范文件、计划文件、`AGENTS.md`、自动推进框架文件（`scripts/auto-pipeline.py`、`scripts/auto_pipeline/**`、`docs/process/**`、`docs/design/auto-pipeline.md`、`.agents/**`）以及未在 `allow_paths` 放行的 `TC-*.json` / `*.jsonl` / `*.tsv` / `docs/tests/tools/**`。\n"
        f"4. **严禁调用 `scripts/req-cli.py`**；**严禁执行 `./bin/restart.sh`、`start.sh`、`stop.sh`**（只允许 `lsof -nP -iTCP:{port_8080} -sTCP:LISTEN` 只读检查）；严禁向 `{port_8080}` 发写请求或写正式库 `baton`；MySQL 自测只用 `baton_check_` 临时库，用完 `DROP DATABASE` 并用 `SHOW DATABASES LIKE 'baton_check_%'` 确认为空；退出前关闭一切自启的临时测试进程；严禁调用浏览器/MCP 工具；严禁使用递归强制删除命令。\n"
        f"5. 提交前按要求跑通测试、`./bin/check.sh`（涉及 `web/` 或接口时必跑）与 casecheck 全量核对完整命令：`{FULL_CASECHECK_STR}`，并批判性审查 `git status` 与完整 `git diff`。\n"
        "6. 回报中的文件名、哈希、进程号、计数必须直接取自当次命令输出，末尾必须包含 `## 与方案不一致之处` 一节（无则写“无”）。\n\n"
        + _common_must_read_block(repo_root, spec_rel, plan_rel, step_info, include_checklist=False)
        + f"\n## 获批方案与审查记录\n- `{approved_plan_path}`\n- `{approved_review_path}`\n\n"
        + f"## 当前原子子目标 `{subgoal_index + 1}/{subgoal_total}` 指令\n\n"
        + subgoal_obj["prompt_markdown"]
        + "\n"
    )


def build_verify_impl_prompt(
    *,
    repo_root: pathlib.Path,
    verify_wt: pathlib.Path,
    run_id: str,
    step_slug_val: str,
    spec_rel: str,
    plan_rel: str,
    step_info: PlanStepInfo,
    base_main_sha: str,
    suite_sha: str,
    approved_plan_path: pathlib.Path,
    approved_review_path: pathlib.Path,
    impl_report_paths: Sequence[pathlib.Path],
    suite_summary_path: pathlib.Path,
    verify_round: int,
    has_new_migrations: bool,
    allow_paths: Sequence[str],
    port_8080: int = 8080,
) -> str:
    allow_json = json.dumps(list(allow_paths), ensure_ascii=False)
    reports_list = "\n".join(f"- `{p}`" for p in impl_report_paths)
    mig_note = (
        "注意：本步在 `server/src/main/resources/db/migration/` 下新增了 Flyway 迁移文件！"
        "若判 `PASS`，你必须在 `baton_check_` 临时库实测迁移并填写非空的 `declared_db_delta.table_counts`（列出所有新增或行数发生变化的表及其迁移后精确行数），缺项将被脚本直接判停。\n"
        if has_new_migrations
        else "本步未新增 Flyway 迁移文件：若判 `PASS`，`declared_db_delta` 请填 `null`。\n"
    )
    return (
        f"你是 Baton 自动推进框架中的独立审查者（只读角色），正在执行步骤 `{step_info.step_id}` 的第 `{verify_round}` 轮实现独立核验（`VERIFY_IMPL`）。\n"
        f"当前工作目录：`{verify_wt}`（已分离头检出 `origin/step-{step_slug_val}` 提交 `{suite_sha}`；基线 `origin/main` 为 `{base_main_sha}`）。\n\n"
        + _common_hard_boundaries_reviewer(run_id, step_slug_val, port_8080)
        + "\n"
        + _common_must_read_block(repo_root, spec_rel, plan_rel, step_info, include_checklist=True)
        + "\n## 本步历史产物与 `VERIFY_SUITE` 全套验证记录\n"
        f"- 获批方案：`{approved_plan_path}`\n"
        f"- 方案审查记录：`{approved_review_path}`\n"
        f"- 调度脚本在 `.worktrees/suite-{step_slug_val}` 刚跑通的全套验证汇总及日志路径：`{suite_summary_path}`\n"
        f"- 实施/修正回报：\n{reports_list}\n"
        f"- 本步 `allow_paths` 白名单：`{allow_json}`\n\n"
        "## 独立核验步骤\n"
        f"1. 用 `lsof -nP -iTCP:{port_8080} -sTCP:LISTEN` 只读确认 `{port_8080}` 在线。\n"
        f"2. 运行 `git log --stat {base_main_sha}..HEAD`、`git diff --name-status -M {base_main_sha}..HEAD` 与 `git diff {base_main_sha}..HEAD`，逐提交、逐行审查全部改动。\n"
        "3. 读取 `VERIFY_SUITE` 的三份日志确认 `./bin/check.sh`、临时库 `@Tag(\"mysql\")` 测试与 casecheck 全量核对真实结果；在此基础上按 `docs/process/review-checklist.md` 全文做深度专项核对（参考实现与 `/tmp` 下独立脚本双算对照、反例测试真能抓错、`lang.*` 纯净性；若本步为 `x.0` 用例设计步，必须逐项执行 `review-checklist.md` 第二章全部 6 条并贴出 `/tmp` 双向规范规则差集脚本与输出）。你可按需自行重跑任何命令。\n"
        "4. 逐项核对实施者回报中的文件名、哈希、计数与实测一致，且包含“与方案不一致之处”一节。\n"
        f"5. 核对本步交付说明 `{delivery_note_rel(step_info.step_id)}`：功能清单覆盖本步新增的全部能力、页面与接口；每条试验的“看什么”与所指用例的期望或页面实际行为一致；“这一步不做的事”与计划行一致。任何不符一律判 `BLOCKING`。\n\n"
        "## 结构化输出要求（R9、R12）\n"
        + mig_note
        + "- 凡有任何需要修改之处，一律列为 `BLOCKING` 并输出 `verdict=\"REVISE\"`，同时在 `fix_subgoals` 给出下一轮追加新提交的原子修正子目标（硬性红线由实施模板统一注入，子目标提示词只写本子目标要做的事，不必重复禁止事项）；严禁“判 `PASS` 但附修改建议”。\n"
        "- **严格收紧 `ESCALATE_USER` 硬阻断边界（`DEC-20261229-02`）**：仅当不修改规范文件就无法合法实现（`needs_spec_change=true`），或未放行既有受保护 `TC-*.json` 用例存在与规范硬冲突的错误期望（`needs_product_decision=true`）时，才输出 `verdict=\"ESCALATE_USER\"`；严禁因普通设计/实现取舍判 `ESCALATE_USER`（有缺陷判 `REVISE`，合规即判 `PASS`）。\n"
        "- `review_markdown` 末尾必须包含 `## 与提示不一致之处` 一节（无则写“无”）。\n"
    )


def build_suite_failure_fix_subgoal(
    *,
    step_id: str,
    round_num: int,
    failure_markdown: str,
) -> List[Dict[str, str]]:
    return [
        {
            "id": f"fix-suite-r{round_num + 1}",
            "title": f"修复第 {round_num} 轮 VERIFY_SUITE 全套验证失败项",
            "prompt_markdown": (
                f"调度脚本在独立工作树 `.worktrees/suite-*` 对你推送的分支运行全套验证（`VERIFY_SUITE`）未通过。\n\n"
                f"### 失败详情与日志路径\n{failure_markdown}\n\n"
                f"请阅读上述日志文件，定位并彻底修复缺陷（严禁篡改受保护的用例期望），在步骤工作树本地验证通过后，"
                f"作为**单个新提交**（提交说明带步骤号 `{step_id}`，严禁 `--amend`）追加并立即 `git push` 到当前步骤分支。"
            ),
        }
    ]
