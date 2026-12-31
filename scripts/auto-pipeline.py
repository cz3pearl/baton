#!/usr/bin/env python3
"""Baton 自动推进框架入口与状态机（仅依赖 Python 3 标准库）。

支持命令：
  python3 scripts/auto-pipeline.py --selftest
  python3 scripts/auto-pipeline.py --status
  python3 scripts/auto-pipeline.py --dry-run-step 3.0
  caffeinate -i python3 scripts/auto-pipeline.py --run
  caffeinate -i python3 scripts/auto-pipeline.py --step 2.11
  caffeinate -i python3 scripts/auto-pipeline.py --resume latest
  python3 scripts/auto-pipeline.py --abandon <运行目录|latest> --reason "<原因>"
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import datetime
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
from typing import Any, Callable, Dict, List, Optional

THIS_FILE = pathlib.Path(__file__).resolve()
SCRIPTS_DIR = THIS_FILE.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from auto_pipeline.agy_runner import (
    AgyCallResult,
    AgyRunner,
    validate_structured_semantics,
)
from auto_pipeline.config import (
    CASECHECK_CMD,
    EXIT_CODE_HALT,
    EXIT_CODE_OK,
    IMPLEMENTER_MODEL,
    MAX_IMPL_FIX_ROUNDS,
    MAX_PLAN_FIX_ROUNDS,
    REVIEWER_FALLBACK_MODEL,
    REVIEWER_MODEL,
    TIMEOUT_GEN_PROMPT_SEC,
    TIMEOUT_IMPL_VERIFY_SEC,
    TIMEOUT_PLAN_SEC,
    VALID_PHASES,
    PipelineConfig,
    PipelineHaltError,
    PlanStepInfo,
    QueueItem,
    build_subprocess_env,
    discover_spec_and_plan,
    extract_plan_step_row,
    load_pipeline_queue,
    step_slug,
)
from auto_pipeline.guards import (
    backup_formal_db,
    capture_db_snapshot,
    capture_readonly_git_snapshot,
    check_protected_paths,
    derive_latest_flyway_version,
    derive_registered_workbench_cases,
    ensure_8080_online,
    git_fetch_origin,
    git_ls_remote_heads,
    has_new_flyway_migrations,
    http_json_request,
    inspect_live_java_listeners,
    parse_casecheck_total_cases,
    verify_db_snapshot_unchanged,
    verify_java_listeners_guard,
    verify_main_anchored,
    verify_no_remote_step_branch,
    verify_no_temp_check_databases,
    verify_readonly_git_unchanged,
    verify_report_has_discrepancy_section,
    verify_step_commit_and_push,
)
from auto_pipeline.merger import (
    SuiteCommands,
    create_step_requirement_ticket,
    run_merge_stage_1,
    run_merge_stage_2,
    run_merge_stage_3,
    run_verify_suite,
)
from auto_pipeline.notifier import (
    PipelineLock,
    append_completed_step_ledger,
    append_non_blocking_observations,
    atomic_write_json,
    check_no_unfinished_formal_runs,
    is_pid_alive_via_ps,
    load_completed_steps_ledger,
    load_validated_state,
    save_validated_state,
    send_macos_notification,
    write_abandoned_markdown,
    write_halted_markdown,
)
from auto_pipeline.prompts import (
    build_draft_plan_prompt,
    build_gen_impl_prompt,
    build_gen_plan_prompt,
    build_implement_subgoal_prompt,
    build_review_plan_prompt,
    build_suite_failure_fix_subgoal,
    build_verify_impl_prompt,
)
from auto_pipeline.worktrees import (
    prepare_detached_worktree,
    prepare_step_worktree,
    remove_worktree_if_exists,
    safe_remove_tmp_baton_dir,
)


PLAN_ROUND_GRANTS_FILE = "plan-round-grants.jsonl"
_PLAN_ROUND_GRANT_KEYS = {"dec_id", "step_id", "plan_fix_round_before", "main_sha", "granted_at"}


def _read_plan_round_grants(step_dir: pathlib.Path) -> List[Dict[str, Any]]:
    """读步骤目录的“批准多给一轮”台账；每行必须是恰好含白名单键的 JSON 对象，否则按第 7 类停下。"""
    path = step_dir / PLAN_ROUND_GRANTS_FILE
    if not path.exists():
        return []
    out: List[Dict[str, Any]] = []
    for no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        try:
            rec = json.loads(line)
        except ValueError as exc:
            raise PipelineHaltError(7, "GRANT_LEDGER_BAD_LINE", f"{path} 第 {no} 行不是合法 JSON: {exc}") from exc
        if not isinstance(rec, dict) or set(rec) != _PLAN_ROUND_GRANT_KEYS or not isinstance(rec.get("plan_fix_round_before"), int):
            raise PipelineHaltError(7, "GRANT_LEDGER_BAD_LINE", f"{path} 第 {no} 行字段不符: {line!r}")
        out.append(rec)
    return out


def _max_numbered_step_file(
    step_dir: pathlib.Path,
    prefix: str,
    suffix: str = ".md",
) -> tuple[int, Optional[pathlib.Path]]:
    """机械扫描步骤目录下形如 `<prefix><正整数><suffix>` 的最大编号及对应路径；忽略 `.in.md`/`.report.md` 辅助文件，其余非法编号后缀一律判第 7 类停机。"""
    if not step_dir.exists():
        return 0, None
    num_re = re.compile(r"^" + re.escape(prefix) + r"([1-9][0-9]*)" + re.escape(suffix) + r"$")
    max_num = 0
    max_path: Optional[pathlib.Path] = None
    for entry in sorted(step_dir.iterdir()):
        if entry.name.endswith(".in.md") or entry.name.endswith(".report.md"):
            continue
        if not entry.name.startswith(prefix) or not entry.name.endswith(suffix):
            continue
        m = num_re.match(entry.name)
        if not m:
            raise PipelineHaltError(
                7,
                "STEP_ROUND_FILENAME_INVALID",
                f"步骤目录存在无法解析轮次编号的文件: {entry}",
            )
        num = int(m.group(1))
        if num > max_num:
            max_num = num
            max_path = entry
    return max_num, max_path


def _resolve_approved_plan_and_review(step_dir: pathlib.Path) -> tuple[pathlib.Path, pathlib.Path]:
    """按步骤目录已有文件机械定位最新获批的 02-plan-r<k>.md 与同号 03-review-plan-r<k>.md。"""
    approved_plan_round, approved_plan_opt = _max_numbered_step_file(step_dir, "02-plan-r", ".md")
    approved_rev_round, approved_review_opt = _max_numbered_step_file(step_dir, "03-review-plan-r", ".md")
    if (
        approved_plan_round <= 0
        or approved_plan_opt is None
        or approved_rev_round != approved_plan_round
        or approved_review_opt is None
    ):
        raise PipelineHaltError(
            7,
            "APPROVED_PLAN_FILES_MISMATCH",
            f"已通过方案与审查文件编号不一致或缺失: plan_r={approved_plan_round}, review_r={approved_rev_round}",
        )
    return approved_plan_opt, approved_review_opt


def _extract_triggering_gen_impl_escalation_reason(
    step_dir: pathlib.Path,
    *,
    require_present: bool,
) -> Optional[str]:
    """机械读取最新一次 04-gen-impl-prompt(-resume<n>).out.json；若为触发当前方案重拟的上报，返回其 escalation_reason。"""
    if not step_dir.exists():
        if require_present:
            raise PipelineHaltError(
                7,
                "GEN_IMPL_ESCALATION_ARTIFACT_MISSING",
                f"GEN_IMPL_PROMPT 上报续跑时步骤目录不存在: {step_dir}",
            )
        return None

    out_re = re.compile(r"^04-gen-impl-prompt(?:-resume([1-9][0-9]*))?\.out\.json$")
    aux_out_re = re.compile(
        r"^04-gen-impl-prompt(?:-resume[1-9][0-9]*)?\.(?:attempt1(?:-[2-9]|-[1-9][0-9]+)?|quota-primary(?:[2-9]|[1-9][0-9]+)?)\.out\.json$"
    )
    candidates: List[tuple[int, pathlib.Path]] = []
    for entry in sorted(step_dir.iterdir()):
        if not entry.name.startswith("04-gen-impl-prompt") or not entry.name.endswith(".out.json"):
            continue
        if aux_out_re.match(entry.name):
            continue
        m = out_re.match(entry.name)
        if not m:
            raise PipelineHaltError(
                7,
                "GEN_IMPL_ARTIFACT_FILENAME_INVALID",
                f"步骤目录存在无法解析编号的 04-gen-impl-prompt 输出文件: {entry}",
            )
        idx = int(m.group(1)) if m.group(1) is not None else 0
        candidates.append((idx, entry))

    if not candidates:
        if require_present:
            raise PipelineHaltError(
                7,
                "GEN_IMPL_ESCALATION_ARTIFACT_MISSING",
                f"GEN_IMPL_PROMPT 上报续跑时缺少 04-gen-impl-prompt*.out.json: {step_dir}",
            )
        return None

    _, latest_out_path = max(candidates, key=lambda pair: pair[0])
    try:
        envelope = json.loads(latest_out_path.read_text(encoding="utf-8"))
    except Exception as exc:
        raise PipelineHaltError(
            7,
            "GEN_IMPL_ESCALATION_JSON_INVALID",
            f"解析 {latest_out_path} 失败: {exc}",
        ) from exc
    if not isinstance(envelope, dict) or not isinstance(envelope.get("structured_output"), dict):
        raise PipelineHaltError(
            7,
            "GEN_IMPL_ESCALATION_STRUCTURED_MISSING",
            f"{latest_out_path} 缺少合法的 structured_output 对象",
        )
    so = envelope["structured_output"]
    is_esc = bool(so.get("needs_spec_change")) or bool(so.get("needs_product_decision")) or so.get("verdict") == "ESCALATE_USER"
    if not is_esc:
        if require_present:
            raise PipelineHaltError(
                7,
                "GEN_IMPL_LATEST_NOT_ESCALATION",
                f"{latest_out_path.name} 的结论不是上报态，无法按 GEN_IMPL_PROMPT 上报续跑",
            )
        return None

    if not require_present:
        in_name = latest_out_path.name[: -len(".out.json")] + ".in.md"
        latest_in_path = latest_out_path.with_name(in_name)
        if latest_in_path.is_file():
            in_txt = latest_in_path.read_text(encoding="utf-8")
            m_plan = re.search(r"02-plan-r([1-9][0-9]*)\.md", in_txt)
            max_plan_num, _ = _max_numbered_step_file(step_dir, "02-plan-r", ".md")
            if m_plan and int(m_plan.group(1)) < max_plan_num:
                return None

    esc_reason = so.get("escalation_reason")
    if not isinstance(esc_reason, str) or not esc_reason.strip():
        raise PipelineHaltError(
            7,
            "GEN_IMPL_ESCALATION_REASON_EMPTY",
            f"{latest_out_path.name} 触发上报但 escalation_reason 为空",
        )
    return esc_reason.strip()


def _next_non_overwriting_artifact_prefix(step_dir: pathlib.Path, base_name: str) -> pathlib.Path:
    """返回不会覆盖任何已有调用产物的 artifact_prefix（常规首次调用返回原名，断点续跑重调追加 -resume<n>）。"""
    def _has_any_artifact(cand_name: str) -> bool:
        for ext in (".in.md", ".out.json", ".err.log", ".meta.json", ".attempt1.out.json", ".attempt1.err.log", ".attempt1.meta.json"):
            if (step_dir / f"{cand_name}{ext}").exists():
                return True
        if step_dir.exists():
            aux_re = re.compile(
                r"^"
                + re.escape(cand_name)
                + r"\.(?:attempt1(?:-[2-9]|-[1-9][0-9]+)?|quota-primary(?:[2-9]|[1-9][0-9]+)?)\.(?:out\.json|err\.log|meta\.json)$"
            )
            for entry in step_dir.iterdir():
                if aux_re.match(entry.name):
                    return True
        return False

    if not _has_any_artifact(base_name):
        return step_dir / base_name
    idx = 1
    while _has_any_artifact(f"{base_name}-resume{idx}"):
        idx += 1
    return step_dir / f"{base_name}-resume{idx}"


@dataclass
class PipelineDeps:
    """运行环境依赖钩子：生产环境使用真实实现，单元测试可注入替身以避免写正式库或重启正式 8080。"""

    ensure_8080_fn: Optional[Callable[[PipelineConfig], int]] = None
    verify_post_8080_fn: Optional[Callable[[PipelineConfig, int], None]] = None
    verify_no_temp_db_fn: Optional[Callable[[PipelineConfig, str], None]] = None
    capture_db_fn: Optional[Callable[[PipelineConfig], Dict[str, Any]]] = None
    backup_db_fn: Optional[Callable[[PipelineConfig, pathlib.Path], None]] = None
    create_ticket_fn: Optional[Callable[[PipelineConfig, str, PlanStepInfo], str]] = None
    merge_stage_2_fn: Optional[Callable[[PipelineConfig, Optional[int], pathlib.Path], int]] = None
    merge_stage_3_fn: Optional[Callable[..., Dict[str, Any]]] = None
    suite_cmds: Optional[SuiteCommands] = None
    suite_skip_live_env_guards: bool = False


class PipelineEngine:
    """自动推进核心状态机（严格按 R1–R17 白名单运转）。"""

    def __init__(self, cfg: PipelineConfig, deps: Optional[PipelineDeps] = None):
        self.cfg = cfg
        self.deps = deps or PipelineDeps()
        self.agy = AgyRunner(cfg)

    # --- 环境钩子委派 ---
    def _ensure_8080(self) -> int:
        if self.deps.ensure_8080_fn is not None:
            return self.deps.ensure_8080_fn(self.cfg)
        return ensure_8080_online(self.cfg)

    def _verify_post_8080(self, expected_pid: int) -> None:
        if self.deps.verify_post_8080_fn is not None:
            self.deps.verify_post_8080_fn(self.cfg, expected_pid)
            return
        listeners = inspect_live_java_listeners()
        verify_java_listeners_guard(listeners, port_8080=self.cfg.port_8080, expected_pid=expected_pid)

    def _verify_no_temp_dbs(self, label: str = "") -> None:
        if self.deps.verify_no_temp_db_fn is not None:
            self.deps.verify_no_temp_db_fn(self.cfg, label)
            return
        verify_no_temp_check_databases(self.cfg, label=label)

    def _capture_db(self) -> Dict[str, Any]:
        if self.deps.capture_db_fn is not None:
            return self.deps.capture_db_fn(self.cfg)
        return capture_db_snapshot(self.cfg)

    def _backup_db(self, out_path: pathlib.Path) -> None:
        if self.deps.backup_db_fn is not None:
            self.deps.backup_db_fn(self.cfg, out_path)
            return
        backup_formal_db(self.cfg, out_path)

    def _create_ticket(self, run_id: str, step_info: PlanStepInfo) -> str:
        if self.deps.create_ticket_fn is not None:
            return self.deps.create_ticket_fn(self.cfg, run_id, step_info)
        return create_step_requirement_ticket(self.cfg, run_id=run_id, step_info=step_info)

    def _log(self, run_dir: pathlib.Path, msg: str) -> None:
        ts = datetime.datetime.now().isoformat(timespec="seconds")
        line = f"[{ts}] {msg}\n"
        run_dir.mkdir(parents=True, exist_ok=True)
        with open(run_dir / "pipeline.log", "a", encoding="utf-8") as f:
            f.write(line)

    def _append_call_index(self, run_dir: pathlib.Path, record: Dict[str, Any]) -> None:
        with open(run_dir / "calls.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps(record, ensure_ascii=False) + "\n")

    def _update_latest_symlink(self, run_dir: pathlib.Path) -> None:
        latest = self.cfg.runs_root / "latest"
        tmp_link = self.cfg.runs_root / f".latest.{os.getpid()}.tmp"
        if tmp_link.exists() or tmp_link.is_symlink():
            tmp_link.unlink()
        os.symlink(run_dir.name, tmp_link)
        os.replace(tmp_link, latest)

    def _init_new_run(self, mode: str, initial_step_id: str, suffix: str = "") -> tuple[pathlib.Path, Dict[str, Any]]:
        ts = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
        run_id = f"{ts}{suffix}"
        run_dir = self.cfg.runs_root / run_id
        idx = 1
        while run_dir.exists():
            run_id = f"{ts}-{idx}{suffix}"
            run_dir = self.cfg.runs_root / run_id
            idx += 1
        run_dir.mkdir(parents=True, exist_ok=True)
        self._update_latest_symlink(run_dir)

        spec_rel, plan_rel = discover_spec_and_plan(self.cfg.repo_root)
        atomic_write_json(
            run_dir / "run-config.json",
            {
                "run_id": run_id,
                "mode": mode,
                "repo_root": str(self.cfg.repo_root),
                "spec_rel": spec_rel,
                "plan_rel": plan_rel,
                "reviewer_model": REVIEWER_MODEL,
                "reviewer_fallback_model": REVIEWER_FALLBACK_MODEL,
                "implementer_model": IMPLEMENTER_MODEL,
                "retry_model_network_delays_sec": list(self.cfg.retry_model_network_delays_sec),
                "retry_git_delay_sec": self.cfg.retry_git_delay_sec,
                "retry_git_max_retries": self.cfg.retry_git_max_retries,
                "created_at": datetime.datetime.now().isoformat(timespec="seconds"),
            },
        )
        state = {
            "schema_version": 1,
            "run_id": run_id,
            "mode": mode,
            "status": "RUNNING",
            "step_id": initial_step_id,
            "phase": "PREFLIGHT",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 0,
            "subgoal_total": 0,
            "req_code": None,
            "base_main_sha": None,
            "prev_branch_anchor_sha": None,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": None,
            "halt_code": None,
            "halt_reason": None,
            "updated_at": datetime.datetime.now().isoformat(timespec="seconds"),
        }
        save_validated_state(run_dir / "state.json", state)
        return run_dir, state

    # --- 顶层入口 ---
    def start_new(self, *, mode: str, target_step_id: Optional[str] = None) -> int:
        queue = load_pipeline_queue(self.cfg.queue_path)
        first_id = target_step_id or queue[0].item_id
        suffix = f"-dryrun-{step_slug(target_step_id)}" if (mode == "dry-run-step" and target_step_id) else ""

        with PipelineLock(self.cfg.runs_root, f"starting-{mode}") as lock:
            if mode in ("run", "step"):
                check_no_unfinished_formal_runs(self.cfg.runs_root, requested_mode=mode)
            run_dir, state = self._init_new_run(mode, first_id, suffix=suffix)
            if lock.taken_over_stale_pid is not None:
                self._log(run_dir, f"检测到已退出的残留锁进程 PID={lock.taken_over_stale_pid}，已按 R11 记录并接管")
            return self._drive(run_dir, state, queue, target_step_id=target_step_id)

    def resume(
        self,
        run_target: str,
        grant_dec: Optional[str] = None,
        accept_rebuilt_branch: bool = False,
    ) -> int:
        if run_target == "latest":
            latest = self.cfg.runs_root / "latest"
            if not latest.exists():
                raise PipelineHaltError(7, "LATEST_RUN_MISSING", f"未找到 latest 运行目录软链: {latest}")
            run_dir = latest.resolve()
        else:
            run_dir = pathlib.Path(run_target).expanduser().resolve()

        with PipelineLock(self.cfg.runs_root, f"resume-{run_dir.name}") as lock:
            state = load_validated_state(run_dir / "state.json")
            if lock.taken_over_stale_pid is not None:
                self._log(run_dir, f"续跑时接管残留锁进程 PID={lock.taken_over_stale_pid}")

            if state["status"] in ("COMPLETED", "DRY_RUN_DONE"):
                self._log(run_dir, f"运行已处于终态 {state['status']}，无需续跑")
                return EXIT_CODE_OK
            if state["status"] == "ABANDONED":
                raise PipelineHaltError(
                    7,
                    "RESUME_ABANDONED_RUN_FORBIDDEN",
                    f"运行 {run_dir} 已处于 ABANDONED（已放弃）状态，不允许续跑",
                )

            queue = load_pipeline_queue(self.cfg.queue_path)
            try:
                self._verify_and_prepare_resume_anchors(
                    run_dir,
                    state,
                    queue,
                    grant_dec=grant_dec,
                    accept_rebuilt_branch=accept_rebuilt_branch,
                )
            except PipelineHaltError as err:
                return self._reject_resume(run_dir, state, err)

            state["status"] = "RUNNING"
            state["halt_category"] = None
            state["halt_code"] = None
            state["halt_reason"] = None
            save_validated_state(run_dir / "state.json", state)
            target_step = state["step_id"] if state["mode"] in ("step", "dry-run-step") else None
            return self._drive(run_dir, state, queue, target_step_id=target_step)

    def abandon(self, run_target: str, reason: str) -> int:
        clean_reason = (reason or "").strip()
        if not clean_reason:
            raise PipelineHaltError(7, "ABANDON_REASON_REQUIRED", "--abandon 必须提供非空的 --reason \"<原因>\"")

        if run_target == "latest":
            latest = self.cfg.runs_root / "latest"
            if not latest.exists():
                raise PipelineHaltError(7, "LATEST_RUN_MISSING", f"未找到 latest 运行目录软链: {latest}")
            run_dir = latest.resolve()
        else:
            run_dir = pathlib.Path(run_target).expanduser().resolve()

        with PipelineLock(self.cfg.runs_root, f"abandon-{run_dir.name}") as lock:
            state = load_validated_state(run_dir / "state.json")
            if lock.taken_over_stale_pid is not None:
                self._log(run_dir, f"放弃运行时接管残留锁进程 PID={lock.taken_over_stale_pid}")

            if state["status"] != "HALTED_FOR_USER":
                raise PipelineHaltError(
                    7,
                    "ABANDON_STATUS_NOT_HALTED",
                    f"--abandon 只接受状态为 HALTED_FOR_USER 的运行，当前状态为 {state['status']!r}",
                )

            if state["phase"] in ("MERGE_STAGE_2", "MERGE_STAGE_3"):
                raise PipelineHaltError(
                    7,
                    "ABANDON_REFUSED_ALREADY_MERGED",
                    f"当前阶段为 {state['phase']}，本步已合入 main，拒绝放弃；只能用 `--resume` 把核对做完。",
                )

            git_fetch_origin(self.cfg.repo_root, retry_delay_sec=self.cfg.retry_git_delay_sec, max_retries=self.cfg.retry_git_max_retries)
            verified_sha = state.get("verified_sha")
            if isinstance(verified_sha, str) and verified_sha.strip():
                v_sha = verified_sha.strip()
                anc = subprocess.run(
                    [
                        "git",
                        "-C",
                        str(self.cfg.repo_root),
                        "merge-base",
                        "--is-ancestor",
                        v_sha,
                        "refs/remotes/origin/main",
                    ],
                    env=build_subprocess_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                if anc.returncode == 0:
                    raise PipelineHaltError(
                        7,
                        "ABANDON_REFUSED_ALREADY_MERGED",
                        f"verified_sha ({v_sha}) 已是 origin/main 的祖先，本步已合入，拒绝放弃；只能用 `--resume` 把核对做完。",
                    )
                if anc.returncode != 1:
                    raise PipelineHaltError(
                        7,
                        "ABANDON_ANCESTOR_CHECK_FAILED",
                        f"检查 verified_sha ({v_sha}) 与 origin/main 的祖先关系失败 (rc={anc.returncode}): {anc.stderr.strip()}",
                    )

                loc_anc = subprocess.run(
                    [
                        "git",
                        "-C",
                        str(self.cfg.repo_root),
                        "merge-base",
                        "--is-ancestor",
                        v_sha,
                        "refs/heads/main",
                    ],
                    env=build_subprocess_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                if loc_anc.returncode == 0:
                    raise PipelineHaltError(
                        7,
                        "ABANDON_REFUSED_ALREADY_MERGED",
                        f"verified_sha ({v_sha}) 已包含在本地 refs/heads/main 中，本步已合入本地主分支，拒绝放弃；请先同步并完成 `--resume`。",
                    )
                if loc_anc.returncode != 1:
                    raise PipelineHaltError(
                        7,
                        "ABANDON_ANCESTOR_CHECK_FAILED",
                        f"检查 verified_sha ({v_sha}) 与本地 refs/heads/main 的祖先关系失败 (rc={loc_anc.returncode}): {loc_anc.stderr.strip()}",
                    )

            step_id_raw = str(state.get("step_id") or "").strip()
            slug = step_slug(step_id_raw) if step_id_raw else ""
            branch_name = f"step-{slug}" if slug else ""

            local_branch_info = "无"
            remote_branch_info = "无"
            if branch_name:
                branch_ref = f"refs/heads/{branch_name}"
                loc_br = subprocess.run(
                    ["git", "-C", str(self.cfg.repo_root), "show-ref", "--verify", "--quiet", branch_ref],
                    env=build_subprocess_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                if loc_br.returncode == 0:
                    loc_rev = subprocess.run(
                        ["git", "-C", str(self.cfg.repo_root), "rev-parse", "--verify", branch_ref],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    loc_sha = loc_rev.stdout.strip() if loc_rev.returncode == 0 else ""
                    if loc_rev.returncode != 0 or not loc_sha:
                        raise PipelineHaltError(
                            7,
                            "ABANDON_SHOW_REF_FAILED",
                            f"解析本地步骤分支 {branch_ref} 哈希失败 (rc={loc_rev.returncode}): {loc_rev.stderr.strip()}",
                        )
                    local_branch_info = f"{branch_name} ({loc_sha})"
                elif loc_br.returncode == 1:
                    local_branch_info = f"无（{branch_name} 不存在）"
                else:
                    raise PipelineHaltError(
                        7,
                        "ABANDON_SHOW_REF_FAILED",
                        f"检查本地步骤分支 {branch_ref} 失败 (rc={loc_br.returncode}): {loc_br.stderr.strip()}",
                    )

                remote_heads = git_ls_remote_heads(
                    self.cfg.repo_root,
                    retry_delay_sec=self.cfg.retry_git_delay_sec,
                    max_retries=self.cfg.retry_git_max_retries,
                )
                matched_sha = None
                for ln in remote_heads:
                    parts = ln.strip().split()
                    if len(parts) >= 2 and parts[1] == branch_ref:
                        matched_sha = parts[0]
                        break
                if matched_sha:
                    remote_branch_info = f"origin/{branch_name} ({matched_sha})"
                else:
                    remote_branch_info = f"无（origin/{branch_name} 不存在）"

            wt_candidates = (
                [f"step-{slug}", f"suite-{slug}", "review-ro", "review-verify", "dryrun-ro"]
                if slug
                else ["review-ro", "review-verify", "dryrun-ro"]
            )
            related_wts = [
                str(self.cfg.worktrees_dir / name)
                for name in wt_candidates
                if (self.cfg.worktrees_dir / name).exists()
            ]

            halted_phase = state.get("phase")
            halted_code = state.get("halt_code")
            state["status"] = "ABANDONED"
            save_validated_state(run_dir / "state.json", state)
            self._log(run_dir, f"ABANDON [phase={halted_phase} code={halted_code}]: {clean_reason}")
            write_abandoned_markdown(
                run_dir,
                state,
                reason=clean_reason,
                local_branch_info=local_branch_info,
                remote_branch_info=remote_branch_info,
                related_worktrees=related_wts,
            )
            return EXIT_CODE_OK

    def _verify_and_prepare_resume_anchors(
        self,
        run_dir: pathlib.Path,
        state: Dict[str, Any],
        queue: List[QueueItem],
        grant_dec: Optional[str] = None,
        accept_rebuilt_branch: bool = False,
    ) -> None:
        """R11、R14、R17：断点续跑前的白名单现场核对；现场与锚点不一致一律拒绝续跑。"""
        phase = state["phase"]
        if phase not in VALID_PHASES:
            raise PipelineHaltError(7, "RESUME_UNKNOWN_PHASE", f"未知阶段: {phase!r}")

        pre_impl_phases = {"PREFLIGHT", "GEN_PLAN_PROMPT", "DRAFT_PLAN", "REVIEW_PLAN", "GEN_IMPL_PROMPT"}
        base_sha = state.get("base_main_sha")
        prev_anchor = state.get("prev_branch_anchor_sha")
        halt_cat = state.get("halt_category")

        if halt_cat in (1, 2):
            if phase not in pre_impl_phases or (base_sha is not None and prev_anchor is not None and prev_anchor != base_sha):
                raise PipelineHaltError(
                    halt_cat,
                    "RESUME_ESCALATION_POST_IMPL",
                    "处在实施及之后的阶段上报（类别 1 或 2）不支持续跑：请先用 `--abandon` 放弃这次运行，记录决定后再重新开始该步。",
                )
            if phase not in ("GEN_PLAN_PROMPT", "REVIEW_PLAN", "GEN_IMPL_PROMPT"):
                raise PipelineHaltError(
                    7,
                    "RESUME_ESCALATION_UNEXPECTED_PRE_IMPL_PHASE",
                    f"实施前阶段 {phase!r} 不应出现类别 1、2 停机，按第 7 类白名单拒绝续跑",
                )

        # 方案修订轮数用完（类别 3）：只有上限已经提高时才能续跑，续跑后在最新一版上接着修订（DEC-20261221-02）
        rounds_exceeded_resume = False
        if state.get("halt_code") == "PLAN_FIX_ROUNDS_EXCEEDED":
            rounds_exceeded_resume = self._check_plan_rounds_exceeded_resumable(run_dir, state, grant_dec)
        elif grant_dec is not None:
            raise PipelineHaltError(
                7,
                "GRANT_PLAN_ROUND_NOT_APPLICABLE",
                f"--grant-plan-round 只用于停在 PLAN_FIX_ROUNDS_EXCEEDED 的运行，当前停下代码为 {state.get('halt_code')!r}",
            )

        self._verify_no_temp_dbs(label="续跑前检查")
        git_fetch_origin(self.cfg.repo_root, retry_delay_sec=self.cfg.retry_git_delay_sec, max_retries=self.cfg.retry_git_max_retries)

        sym = subprocess.run(
            ["git", "-C", str(self.cfg.repo_root), "symbolic-ref", "--short", "HEAD"],
            stdout=subprocess.PIPE,
            text=True,
        )
        st_main = subprocess.run(
            ["git", "-C", str(self.cfg.repo_root), "status", "--porcelain"],
            stdout=subprocess.PIPE,
            text=True,
        )
        if sym.returncode != 0 or sym.stdout.strip() != "main" or st_main.stdout.strip() != "":
            raise PipelineHaltError(7, "RESUME_MAIN_DIRTY", "主工作区不在干净的 main 分支上，拒绝续跑")

        loc_main = subprocess.check_output(["git", "-C", str(self.cfg.repo_root), "rev-parse", "main"], text=True).strip()
        rem_main = subprocess.check_output(["git", "-C", str(self.cfg.repo_root), "rev-parse", "origin/main"], text=True).strip()
        if loc_main != rem_main:
            raise PipelineHaltError(7, "RESUME_MAIN_NOT_SYNCED", f"本地 main ({loc_main}) != origin/main ({rem_main})，拒绝续跑")
        if rounds_exceeded_resume and grant_dec is not None:
            self._verify_plan_round_grant_decision(rem_main, grant_dec, state["step_id"], run_dir.name)

        q_map = {it.item_id: it for it in queue}
        cur_id = state["step_id"]
        if cur_id not in q_map:
            raise PipelineHaltError(7, "RESUME_STEP_NOT_IN_QUEUE", f"状态文件中的步骤 {cur_id!r} 不在当前队列中")
        cur_item = q_map[cur_id]

        if accept_rebuilt_branch:
            post_impl_reanchor_phases = ("IMPLEMENT", "VERIFY_SUITE", "VERIFY_IMPL", "FIX_LOOP", "MERGE_STAGE_1")
            if phase not in post_impl_reanchor_phases or not base_sha or rem_main == base_sha:
                raise PipelineHaltError(
                    7,
                    "ACCEPT_REBUILT_BRANCH_NOT_APPLICABLE",
                    f"--accept-rebuilt-branch 仅用于实施及合入前阶段且 origin/main 已快进前进的情形 "
                    f"(phase={phase!r}, base={base_sha!r}, origin/main={rem_main!r})",
                )

        # 门禁项恢复
        if cur_item.kind in ("USER_DECISION_GATE", "MILESTONE_GATE"):
            state["base_main_sha"] = rem_main
            state["prev_branch_anchor_sha"] = rem_main
            return

        slug = step_slug(cur_id)
        step_wt = self.cfg.worktrees_dir / f"step-{slug}"

        if halt_cat in (1, 2):
            if not base_sha or rem_main == base_sha:
                raise PipelineHaltError(
                    halt_cat,
                    "RESUME_ESCALATION_UNANSWERED",
                    "上报的问题尚未合入答复（origin/main 仍等于 base_main_sha）：请先把答复写进 docs/process/decisions.md（或修改规范）并合入 main，再续跑。",
                )

        if phase in pre_impl_phases and (base_sha is None or prev_anchor == base_sha):
            # 尚无任何步骤提交：检查步骤工作树与本地步骤分支；若 main 因用户写入决定前进了则严格按序清理并同步新基线
            branch_ref = f"refs/heads/step-{slug}"
            if base_sha and rem_main != base_sha:
                # 1. origin/main 必须是原 base_sha 的快进后代（区分退出码 0 / 1 / 其他）
                anc_res = subprocess.run(
                    ["git", "-C", str(self.cfg.repo_root), "merge-base", "--is-ancestor", base_sha, rem_main],
                    env=build_subprocess_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                if anc_res.returncode == 1:
                    raise PipelineHaltError(
                        7,
                        "RESUME_MAIN_NOT_FAST_FORWARD",
                        f"origin/main ({rem_main}) 不是原基线 base_main_sha ({base_sha}) 的后代（发生回退或改写），拒绝续跑",
                    )
                if anc_res.returncode != 0:
                    raise PipelineHaltError(
                        7,
                        "RESUME_MAIN_ANCESTOR_CHECK_FAILED",
                        f"检查 base_main_sha ({base_sha}) 与 origin/main ({rem_main}) 祖先关系失败 (rc={anc_res.returncode}): {anc_res.stderr.strip()}",
                    )

                next_phase = phase
                if halt_cat in (1, 2):
                    step_dir = run_dir / "steps" / slug
                    if phase == "GEN_PLAN_PROMPT":
                        plan_prompt_file = step_dir / "01-plan-prompt.md"
                        if plan_prompt_file.exists():
                            raise PipelineHaltError(
                                7,
                                "PLAN_PROMPT_ALREADY_EXISTS",
                                f"GEN_PLAN_PROMPT 上报续跑时 01-plan-prompt.md 已存在，拒绝覆盖: {plan_prompt_file}",
                            )
                        next_phase = "GEN_PLAN_PROMPT"
                    elif phase == "REVIEW_PLAN":
                        rev_num, rev_opt = _max_numbered_step_file(step_dir, "03-review-plan-r", ".md")
                        if rev_num <= 0 or rev_opt is None:
                            raise PipelineHaltError(
                                7,
                                "REVIEW_PLAN_RESUME_MISSING_REVIEW",
                                f"REVIEW_PLAN 上报续跑时缺少已有审查意见文件: {step_dir}",
                            )
                        next_phase = "DRAFT_PLAN"
                    elif phase == "GEN_IMPL_PROMPT":
                        if (step_dir / "04-impl-subgoals.json").exists():
                            raise PipelineHaltError(
                                7,
                                "IMPL_SUBGOALS_ALREADY_EXISTS",
                                f"GEN_IMPL_PROMPT 上报续跑时 04-impl-subgoals.json 已存在: {step_dir / '04-impl-subgoals.json'}",
                            )
                        _resolve_approved_plan_and_review(step_dir)
                        _extract_triggering_gen_impl_escalation_reason(step_dir, require_present=True)
                        next_phase = "DRAFT_PLAN"
                    else:
                        raise PipelineHaltError(
                            7,
                            "RESUME_ESCALATION_UNEXPECTED_PRE_IMPL_PHASE",
                            f"实施前阶段 {phase!r} 不应出现类别 1、2 停机，按第 7 类白名单拒绝续跑",
                        )
                elif rounds_exceeded_resume:
                    next_phase = "DRAFT_PLAN"

                # 2. 确认远端没有 step-<slug>
                verify_no_remote_step_branch(
                    self.cfg.repo_root,
                    cur_id,
                    retry_delay_sec=self.cfg.retry_git_delay_sec,
                    max_retries=self.cfg.retry_git_max_retries,
                )

                # 3. 步骤工作树存在时：必须干净且 HEAD == base_sha，然后移除
                if step_wt.exists():
                    wt_st_res = subprocess.run(
                        ["git", "-C", str(step_wt), "status", "--porcelain"],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    wt_head_res = subprocess.run(
                        ["git", "-C", str(step_wt), "rev-parse", "HEAD"],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    if wt_st_res.returncode != 0 or wt_head_res.returncode != 0:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_WORKTREE_INSPECT_FAILED",
                            f"无法检查步骤工作树 {step_wt}: status_rc={wt_st_res.returncode}, head_rc={wt_head_res.returncode}",
                        )
                    wt_st = wt_st_res.stdout.strip()
                    wt_head = wt_head_res.stdout.strip()
                    if wt_st != "" or wt_head != base_sha:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_WORKTREE_DIRTY",
                            f"实施前阶段但步骤工作树已被改动 (status={wt_st!r}, head={wt_head})，拒绝续跑",
                        )
                    try:
                        remove_worktree_if_exists(self.cfg.repo_root, step_wt, force=True)
                    except PipelineHaltError as wt_err:
                        raise PipelineHaltError(7, "RESUME_PRE_IMPL_WORKTREE_REMOVE_FAILED", wt_err.detail) from wt_err

                # 4. 不论工作树在不在，都检查本地 refs/heads/step-<slug>：存在则必须指向 base_sha，删除后复核已不存在
                br_show = subprocess.run(
                    ["git", "-C", str(self.cfg.repo_root), "show-ref", "--verify", "--quiet", branch_ref],
                    env=build_subprocess_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                if br_show.returncode == 0:
                    br_rev = subprocess.run(
                        ["git", "-C", str(self.cfg.repo_root), "rev-parse", "--verify", branch_ref],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    br_sha = br_rev.stdout.strip() if br_rev.returncode == 0 else ""
                    if br_rev.returncode != 0 or not br_sha:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_SHOW_REF_FAILED",
                            f"解析本地分支 {branch_ref} 哈希失败 (rc={br_rev.returncode}): {br_rev.stderr.strip()}",
                        )
                    if br_sha != base_sha:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_BRANCH_MISMATCH",
                            f"实施前阶段本地分支 step-{slug} ({br_sha}) 不等于原基线 {base_sha}，拒绝续跑",
                        )
                    del_br = subprocess.run(
                        ["git", "-C", str(self.cfg.repo_root), "branch", "-D", f"step-{slug}"],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    if del_br.returncode != 0:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_BRANCH_DELETE_FAILED",
                            f"删除旧基线本地分支 step-{slug} 失败 (rc={del_br.returncode}): {del_br.stderr.strip()}",
                        )
                    br_gone = subprocess.run(
                        ["git", "-C", str(self.cfg.repo_root), "show-ref", "--verify", "--quiet", branch_ref],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    if br_gone.returncode != 1:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_BRANCH_STILL_EXISTS",
                            f"删除本地分支 step-{slug} 后复核仍未消失 (rc={br_gone.returncode})",
                        )
                elif br_show.returncode != 1:
                    raise PipelineHaltError(
                        7,
                        "RESUME_PRE_IMPL_SHOW_REF_FAILED",
                        f"检查本地分支 {branch_ref} 失败 (rc={br_show.returncode}): {br_show.stderr.strip()}",
                    )

                # 5. 将 .worktrees/review-ro 重置到新基线 rem_main
                try:
                    prepare_detached_worktree(self.cfg.repo_root, "review-ro", rem_main)
                except PipelineHaltError as rv_err:
                    raise PipelineHaltError(7, "RESUME_REVIEW_WORKTREE_SYNC_FAILED", rv_err.detail) from rv_err

                self._log(run_dir, f"实施前阶段检测到 main 更新 ({base_sha[:7]} -> {rem_main[:7]})，已清理旧分支并同步基线继续")
                state["base_main_sha"] = rem_main
                state["prev_branch_anchor_sha"] = rem_main
                state["phase"] = next_phase
                if rounds_exceeded_resume:
                    self._apply_plan_rounds_resume(run_dir, state, grant_dec, rem_main)
                return

            if step_wt.exists():
                wt_st = subprocess.check_output(["git", "-C", str(step_wt), "status", "--porcelain"], text=True).strip()
                wt_head = subprocess.check_output(["git", "-C", str(step_wt), "rev-parse", "HEAD"], text=True).strip()
                if wt_st != "" or (base_sha and wt_head != base_sha):
                    raise PipelineHaltError(
                        7,
                        "RESUME_PRE_IMPL_WORKTREE_DIRTY",
                        f"实施前阶段但步骤工作树已被改动 (status={wt_st!r}, head={wt_head})，拒绝续跑",
                    )
            elif base_sha:
                br_show_same = subprocess.run(
                    ["git", "-C", str(self.cfg.repo_root), "show-ref", "--verify", "--quiet", branch_ref],
                    env=build_subprocess_env(),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                if br_show_same.returncode == 0:
                    br_rev_same = subprocess.run(
                        ["git", "-C", str(self.cfg.repo_root), "rev-parse", "--verify", branch_ref],
                        env=build_subprocess_env(),
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                    )
                    br_sha = br_rev_same.stdout.strip() if br_rev_same.returncode == 0 else ""
                    if br_rev_same.returncode != 0 or not br_sha:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_SHOW_REF_FAILED",
                            f"解析本地分支 {branch_ref} 哈希失败 (rc={br_rev_same.returncode}): {br_rev_same.stderr.strip()}",
                        )
                    if br_sha != base_sha:
                        raise PipelineHaltError(
                            7,
                            "RESUME_PRE_IMPL_BRANCH_MISMATCH",
                            f"实施前阶段本地分支 step-{slug} ({br_sha}) 不等于基线 {base_sha}，拒绝续跑",
                        )
                elif br_show_same.returncode != 1:
                    raise PipelineHaltError(
                        7,
                        "RESUME_PRE_IMPL_SHOW_REF_FAILED",
                        f"检查本地分支 {branch_ref} 失败 (rc={br_show_same.returncode}): {br_show_same.stderr.strip()}",
                    )
            if rounds_exceeded_resume:
                state["phase"] = "DRAFT_PLAN"
                self._apply_plan_rounds_resume(run_dir, state, grant_dec, rem_main)
            return

        # 实施及合入阶段：严格核对现场锚点
        if phase in ("IMPLEMENT", "VERIFY_SUITE", "VERIFY_IMPL", "FIX_LOOP", "MERGE_STAGE_1"):
            if rem_main != base_sha:
                if accept_rebuilt_branch:
                    self._verify_and_apply_rebuilt_step_branch(run_dir, state, cur_item, rem_main)
                    return
                raise PipelineHaltError(
                    4,
                    "RESUME_MAIN_ADVANCED_DURING_STEP",
                    f"步骤已有提交期间 origin/main 前进了 ({base_sha} -> {rem_main})，按 R14 拒绝自动续跑，交交互会话重建分支",
                )
            if not step_wt.exists():
                raise PipelineHaltError(7, "RESUME_STEP_WORKTREE_MISSING", f"找不到步骤工作树 {step_wt}，拒绝续跑")
            wt_st = subprocess.check_output(["git", "-C", str(step_wt), "status", "--porcelain"], text=True).strip()
            if wt_st != "":
                raise PipelineHaltError(7, "RESUME_STEP_WORKTREE_DIRTY", f"步骤工作树有未提交脏文件: {wt_st}，拒绝续跑")
            wt_head = subprocess.check_output(["git", "-C", str(step_wt), "rev-parse", "HEAD"], text=True).strip()
            rem_br = subprocess.run(
                ["git", "-C", str(self.cfg.repo_root), "rev-parse", f"refs/remotes/origin/step-{slug}"],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            rem_br_sha = rem_br.stdout.strip() if rem_br.returncode == 0 else None
            # 首轮子目标尚未产出提交时远端分支可能还不存在，此时 wt_head 必须等于 base_sha == prev_anchor
            if prev_anchor == base_sha and rem_br_sha is None:
                if wt_head != base_sha:
                    raise PipelineHaltError(7, "RESUME_ANCHOR_MISMATCH", f"存在未推送本地提交 ({wt_head} != {base_sha})，拒绝续跑")
            else:
                if wt_head != prev_anchor or rem_br_sha != prev_anchor:
                    raise PipelineHaltError(
                        7,
                        "RESUME_ANCHOR_MISMATCH",
                        f"步骤分支头与 state.json 锚点不一致: local={wt_head}, remote={rem_br_sha}, anchor={prev_anchor}",
                    )
            return

        if phase in ("MERGE_STAGE_2", "MERGE_STAGE_3"):
            verified = state.get("verified_sha")
            if not verified or rem_main != verified:
                raise PipelineHaltError(
                    7,
                    "RESUME_MERGE_ANCHOR_MISMATCH",
                    f"合入后阶段 {phase} 但 origin/main ({rem_main}) != verified_sha ({verified})，拒绝续跑",
                )
            return

        if phase == "NEXT_STEP":
            return

        raise PipelineHaltError(7, "RESUME_PHASE_UNHANDLED", f"白名单拒绝在此状态续跑: {phase!r}")

    def _compute_commit_patch_id(self, commit_sha: str) -> str:
        """运行 `git show <sha> | git patch-id --stable` 返回稳定补丁摘要（R14）。"""
        show_res = subprocess.run(
            ["git", "-C", str(self.cfg.repo_root), "show", commit_sha],
            env=build_subprocess_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=60,
        )
        if show_res.returncode != 0:
            err_txt = show_res.stderr.decode("utf-8", errors="replace").strip()
            raise PipelineHaltError(7, "REBUILT_PATCH_ID_SHOW_FAILED", f"git show {commit_sha} 失败: {err_txt}")
        pid_res = subprocess.run(
            ["git", "-C", str(self.cfg.repo_root), "patch-id", "--stable"],
            env=build_subprocess_env(),
            input=show_res.stdout,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=60,
        )
        if pid_res.returncode != 0:
            err_txt = pid_res.stderr.decode("utf-8", errors="replace").strip()
            raise PipelineHaltError(7, "REBUILT_PATCH_ID_COMPUTE_FAILED", f"git patch-id ({commit_sha}) 失败: {err_txt}")
        out_txt = pid_res.stdout.decode("utf-8", errors="replace").strip()
        parts = out_txt.split()
        if not parts or not re.fullmatch(r"[0-9a-f]{40,64}", parts[0]):
            raise PipelineHaltError(7, "REBUILT_PATCH_ID_EMPTY", f"提交 {commit_sha} 的 patch-id 输出为空或非法: {out_txt!r}")
        return parts[0]

    def _verify_and_apply_rebuilt_step_branch(
        self,
        run_dir: pathlib.Path,
        state: Dict[str, Any],
        cur_item: QueueItem,
        rem_main: str,
    ) -> None:
        """AGENTS.md 第 6.14 条（R14）：机械核验交互会话已从最新 main 按原顺序 cherry-pick 重建步骤分支且逐提交 patch-id 完全相同。"""
        old_base_sha = str(state.get("base_main_sha") or "").strip()
        old_prev_anchor = str(state.get("prev_branch_anchor_sha") or "").strip()
        if not old_base_sha or not old_prev_anchor:
            raise PipelineHaltError(7, "REBUILT_MISSING_STATE_ANCHOR", "state.json 缺少 base_main_sha 或 prev_branch_anchor_sha")

        anc_main = subprocess.run(
            ["git", "-C", str(self.cfg.repo_root), "merge-base", "--is-ancestor", old_base_sha, rem_main],
            env=build_subprocess_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        if anc_main.returncode == 1:
            raise PipelineHaltError(
                7,
                "REBUILT_MAIN_NOT_FAST_FORWARD",
                f"origin/main ({rem_main}) 不是原 base_main_sha ({old_base_sha}) 的快进后代，拒绝接受重建分支",
            )
        if anc_main.returncode != 0:
            raise PipelineHaltError(
                7,
                "REBUILT_MAIN_ANCESTOR_CHECK_FAILED",
                f"检查 base_main_sha 与 origin/main 祖先关系失败 (rc={anc_main.returncode}): {anc_main.stderr.strip()}",
            )

        slug = step_slug(cur_item.item_id)
        branch_name = f"step-{slug}"
        branch_ref = f"refs/heads/{branch_name}"
        step_wt = self.cfg.worktrees_dir / branch_name
        if not step_wt.exists():
            raise PipelineHaltError(7, "RESUME_STEP_WORKTREE_MISSING", f"找不到步骤工作树 {step_wt}，拒绝续跑")
        wt_st = subprocess.check_output(["git", "-C", str(step_wt), "status", "--porcelain"], text=True).strip()
        if wt_st != "":
            raise PipelineHaltError(7, "RESUME_STEP_WORKTREE_DIRTY", f"步骤工作树有未提交脏文件: {wt_st}，拒绝续跑")
        wt_sym = subprocess.run(
            ["git", "-C", str(step_wt), "symbolic-ref", "--short", "HEAD"],
            env=build_subprocess_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        if wt_sym.returncode != 0 or wt_sym.stdout.strip() != branch_name:
            raise PipelineHaltError(
                7,
                "REBUILT_WORKTREE_WRONG_BRANCH",
                f"步骤工作树不在分支 {branch_name} 上: {wt_sym.stdout.strip()!r}",
            )
        wt_head = subprocess.check_output(["git", "-C", str(step_wt), "rev-parse", "HEAD"], text=True).strip()

        remote_heads = git_ls_remote_heads(
            self.cfg.repo_root,
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )
        ls_rem_sha: Optional[str] = None
        for ln in remote_heads:
            parts = ln.split()
            if len(parts) >= 2 and parts[1] == branch_ref:
                ls_rem_sha = parts[0]
                break

        verified_commit_cnt = 0
        if old_prev_anchor == old_base_sha:
            if ls_rem_sha is not None or wt_head != rem_main:
                raise PipelineHaltError(
                    7,
                    "REBUILT_ZERO_COMMIT_ANCHOR_MISMATCH",
                    f"原步骤尚无提交时重建工作树必须位于最新 main 且无远端步骤分支 (wt_head={wt_head}, remote={ls_rem_sha})",
                )
        else:
            if ls_rem_sha is None or wt_head != ls_rem_sha:
                raise PipelineHaltError(
                    7,
                    "REBUILT_REMOTE_HEAD_MISMATCH",
                    f"重建分支本地头与远端 origin/{branch_name} 不一致: local={wt_head}, remote={ls_rem_sha}",
                )
            anc_wt = subprocess.run(
                ["git", "-C", str(step_wt), "merge-base", "--is-ancestor", rem_main, wt_head],
                env=build_subprocess_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            if anc_wt.returncode != 0:
                raise PipelineHaltError(
                    4,
                    "REBUILT_NOT_BASED_ON_NEW_MAIN",
                    f"重建分支头 {wt_head} 不是基于最新 origin/main ({rem_main}) 构建的",
                )
            old_obj = subprocess.run(
                ["git", "-C", str(self.cfg.repo_root), "cat-file", "-e", f"{old_prev_anchor}^{{commit}}"],
                env=build_subprocess_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            if old_obj.returncode != 0:
                raise PipelineHaltError(
                    7,
                    "REBUILT_OLD_ANCHOR_MISSING",
                    f"本地对象库中找不到原锚点提交 {old_prev_anchor}，无法机械核对 patch-id",
                )
            old_commits = [
                ln.strip()
                for ln in subprocess.check_output(
                    ["git", "-C", str(self.cfg.repo_root), "rev-list", "--reverse", f"{old_base_sha}..{old_prev_anchor}"],
                    text=True,
                ).splitlines()
                if ln.strip()
            ]
            new_commits = [
                ln.strip()
                for ln in subprocess.check_output(
                    ["git", "-C", str(self.cfg.repo_root), "rev-list", "--reverse", f"{rem_main}..{wt_head}"],
                    text=True,
                ).splitlines()
                if ln.strip()
            ]
            if not old_commits or len(new_commits) != len(old_commits):
                raise PipelineHaltError(
                    4,
                    "REBUILT_COMMIT_COUNT_MISMATCH",
                    f"重建分支提交数与原分支不一致: old={len(old_commits)} ({old_base_sha[:7]}..{old_prev_anchor[:7]}), "
                    f"new={len(new_commits)} ({rem_main[:7]}..{wt_head[:7]})",
                )
            for idx, (old_c, new_c) in enumerate(zip(old_commits, new_commits), start=1):
                old_pid = self._compute_commit_patch_id(old_c)
                new_pid = self._compute_commit_patch_id(new_c)
                if old_pid != new_pid:
                    raise PipelineHaltError(
                        4,
                        "REBUILT_PATCH_ID_MISMATCH",
                        f"重建分支第 {idx}/{len(old_commits)} 个提交 patch-id 不一致: "
                        f"old={old_c[:12]}({old_pid[:12]}) != new={new_c[:12]}({new_pid[:12]})",
                    )
                old_subj = subprocess.check_output(
                    ["git", "-C", str(self.cfg.repo_root), "log", "-1", "--format=%s", old_c],
                    text=True,
                ).strip()
                new_subj = subprocess.check_output(
                    ["git", "-C", str(self.cfg.repo_root), "log", "-1", "--format=%s", new_c],
                    text=True,
                ).strip()
                if old_subj != new_subj or cur_item.item_id not in new_subj:
                    raise PipelineHaltError(
                        4,
                        "REBUILT_COMMIT_SUBJECT_MISMATCH",
                        f"重建分支第 {idx} 个提交标题不符: old={old_subj!r}, new={new_subj!r}",
                    )
            check_protected_paths(step_wt, rem_main, wt_head, allow_paths=cur_item.allow_paths)
            verified_commit_cnt = len(new_commits)

        prepare_detached_worktree(self.cfg.repo_root, "review-ro", rem_main)
        old_phase = state["phase"]
        state["base_main_sha"] = rem_main
        state["prev_branch_anchor_sha"] = wt_head
        state["suite_sha"] = None
        state["verified_sha"] = None
        if old_phase in ("VERIFY_IMPL", "MERGE_STAGE_1"):
            state["phase"] = "VERIFY_SUITE"
        self._log(
            run_dir,
            f"核验通过按 R14 重建的步骤分支 {branch_name}: base_main {old_base_sha[:7]} -> {rem_main[:7]}, "
            f"anchor {old_prev_anchor[:7]} -> {wt_head[:7]} ({verified_commit_cnt} 个提交 patch-id 完全一致, "
            f"phase {old_phase} -> {state['phase']})",
        )

    def _check_plan_rounds_exceeded_resumable(
        self, run_dir: pathlib.Path, state: Dict[str, Any], grant_dec: Optional[str] = None
    ) -> bool:
        """只读核对“方案修订轮数用完”能否续跑；不改 state，不动任何文件。认不出的一律拒绝。

        两条路：上限已经提高（不带 grant_dec）；或上限未提高、由用户按次批准多给一轮（带 grant_dec，DEC-20261221-03）。
        """
        if state.get("halt_category") != 3 or state.get("phase") != "REVIEW_PLAN":
            raise PipelineHaltError(
                7,
                "RESUME_PLAN_FIX_ROUNDS_UNEXPECTED_STATE",
                f"PLAN_FIX_ROUNDS_EXCEEDED 只应出现在类别 3、REVIEW_PLAN 阶段，当前为类别 {state.get('halt_category')!r}、阶段 {state.get('phase')!r}",
            )
        done = state["plan_fix_round"]
        step_dir = run_dir / "steps" / step_slug(state["step_id"])
        if grant_dec is None:
            if done >= MAX_PLAN_FIX_ROUNDS:
                raise PipelineHaltError(
                    3,
                    "RESUME_PLAN_FIX_ROUNDS_STILL_EXCEEDED",
                    f"方案修订上限为 {MAX_PLAN_FIX_ROUNDS} 轮，本步已修订 {done} 轮：把批准多给一轮的决定合入 main 后用 "
                    "`--resume latest --grant-plan-round <决定编号>` 续跑，或提高上限，或用 --abandon 放弃",
                )
        else:
            if done < MAX_PLAN_FIX_ROUNDS:
                raise PipelineHaltError(
                    7,
                    "GRANT_PLAN_ROUND_UNNEEDED",
                    f"上限 {MAX_PLAN_FIX_ROUNDS} 轮已高于已修订的 {done} 轮，直接续跑即可，不要带 --grant-plan-round",
                )
            for rec in _read_plan_round_grants(step_dir):
                if rec["dec_id"] == grant_dec:
                    raise PipelineHaltError(
                        7,
                        "GRANT_PLAN_ROUND_DEC_ALREADY_USED",
                        f"决定 {grant_dec} 已在本步批准过一轮（修订第 {rec['plan_fix_round_before'] + 1} 轮），每次多给一轮都要一条新的决定",
                    )
        k = done + 1
        plan_num, _ = _max_numbered_step_file(step_dir, "02-plan-r", ".md")
        rev_num, _ = _max_numbered_step_file(step_dir, "03-review-plan-r", ".md")
        if plan_num != k or rev_num != k:
            raise PipelineHaltError(
                7,
                "RESUME_PLAN_FIX_ROUNDS_FILES_MISMATCH",
                f"已修订 {done} 轮，应恰有第 1–{k} 版方案与审查；实际最大方案号 {plan_num}、最大审查号 {rev_num}: {step_dir}",
            )
        out_path = step_dir / f"03-review-plan-r{k}.out.json"
        try:
            verdict = (json.loads(out_path.read_text(encoding="utf-8")).get("structured_output") or {}).get("verdict")
        except (OSError, ValueError, AttributeError) as exc:
            raise PipelineHaltError(
                7,
                "RESUME_PLAN_FIX_ROUNDS_REVIEW_UNREADABLE",
                f"读不出第 {k} 轮审查结论: {out_path}: {exc}",
            ) from exc
        if verdict != "REVISE":
            raise PipelineHaltError(
                7,
                "RESUME_PLAN_FIX_ROUNDS_VERDICT_NOT_REVISE",
                f"第 {k} 轮审查结论应为 REVISE，实际为 {verdict!r}: {out_path}",
            )
        return True

    def _verify_plan_round_grant_decision(self, main_sha: str, dec_id: str, step_id: str, run_id: str) -> None:
        """只读核对 main 上的决定记录：恰有一个 `## <dec_id>：` 标题，且该条写明本步编号与本次运行号（均带反引号）。"""
        res = subprocess.run(
            ["git", "-C", str(self.cfg.repo_root), "show", f"{main_sha}:docs/process/decisions.md"],
            env=build_subprocess_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        if res.returncode != 0:
            raise PipelineHaltError(
                7,
                "GRANT_PLAN_ROUND_DECISIONS_UNREADABLE",
                f"读不出 main 上的 docs/process/decisions.md (rc={res.returncode}): {res.stderr.strip()}",
            )
        lines = res.stdout.splitlines()
        heads = [i for i, ln in enumerate(lines) if ln.startswith(f"## {dec_id}：")]
        if len(heads) != 1:
            raise PipelineHaltError(
                7,
                "GRANT_PLAN_ROUND_DECISION_NOT_FOUND",
                f"main 上的决定记录中以 `## {dec_id}：` 开头的标题应恰有 1 个，实际 {len(heads)} 个",
            )
        start = heads[0]
        end = next((i for i in range(start + 1, len(lines)) if lines[i].startswith("## DEC-")), len(lines))
        body = "\n".join(lines[start:end])
        missing = [tok for tok in (f"`{step_id}`", f"`{run_id}`") if tok not in body]
        if missing:
            raise PipelineHaltError(
                7,
                "GRANT_PLAN_ROUND_DECISION_MISMATCH",
                f"决定 {dec_id} 没有写明 {'、'.join(missing)}：批准多给一轮的决定必须写明步骤编号与运行号",
            )

    def _apply_plan_rounds_resume(
        self, run_dir: pathlib.Path, state: Dict[str, Any], grant_dec: Optional[str], main_sha: str
    ) -> None:
        """核对全部通过后才调用：计入这次返工，按批准方式记日志；批准多给一轮的另记入步骤目录的批准台账。"""
        before = state["plan_fix_round"]
        state["plan_fix_round"] = before + 1
        if grant_dec is None:
            self._log(run_dir, f"方案修订上限已提高到 {MAX_PLAN_FIX_ROUNDS} 轮：续跑进入第 {state['plan_fix_round']} 轮修订")
            return
        step_dir = run_dir / "steps" / step_slug(state["step_id"])
        rec = {
            "dec_id": grant_dec,
            "step_id": state["step_id"],
            "plan_fix_round_before": before,
            "main_sha": main_sha,
            "granted_at": datetime.datetime.now().isoformat(timespec="seconds"),
        }
        with open(step_dir / PLAN_ROUND_GRANTS_FILE, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        self._log(
            run_dir,
            f"按决定 {grant_dec} 批准多给一轮：续跑进入第 {state['plan_fix_round']} 轮修订（上限 {MAX_PLAN_FIX_ROUNDS} 轮）",
        )

    def _reject_resume(self, run_dir: pathlib.Path, state: Dict[str, Any], err: PipelineHaltError) -> int:
        """拒绝续跑时绝不修改 state.json 与 HALTED.md，只写 pipeline.log、打印 stderr、发 osascript 通知并返回退出码 20。"""
        self._log(run_dir, f"RESUME_REJECTED [cat={err.category} code={err.code} exit={EXIT_CODE_HALT}]: {err.detail}")
        print(str(err), file=sys.stderr)
        send_macos_notification(
            f"步骤 {state.get('step_id')}: {err.detail}",
            title="Baton 自动推进拒绝续跑",
            subtitle=f"第 {err.category} 类 · {err.code}",
            enabled=self.cfg.enable_osascript,
        )
        return EXIT_CODE_HALT

    def _halt(self, run_dir: pathlib.Path, state: Dict[str, Any], err: PipelineHaltError) -> int:
        state["status"] = "HALTED_FOR_USER"
        state["halt_category"] = err.category
        state["halt_code"] = err.code
        state["halt_reason"] = err.detail
        save_validated_state(run_dir / "state.json", state)
        write_halted_markdown(run_dir, state, err)
        self._log(run_dir, f"HALT [cat={err.category} code={err.code} exit={err.exit_code}]: {err.detail}")
        send_macos_notification(
            f"步骤 {state.get('step_id')}: {err.detail}",
            title="Baton 自动推进已停下",
            subtitle=f"第 {err.category} 类 · {err.code}",
            enabled=self.cfg.enable_osascript,
        )
        return err.exit_code

    def _drive(
        self,
        run_dir: pathlib.Path,
        state: Dict[str, Any],
        queue: List[QueueItem],
        *,
        target_step_id: Optional[str],
    ) -> int:
        try:
            if state["mode"] == "dry-run-step":
                if not target_step_id:
                    raise PipelineHaltError(7, "DRY_RUN_MISSING_STEP", "--dry-run-step 缺少步骤号")
                q_item = self._find_step_item(queue, target_step_id, check_open_decision_gate=False)
                self._run_dry_run_step(run_dir, state, q_item)
                return EXIT_CODE_OK

            if state["mode"] == "step":
                if not target_step_id:
                    raise PipelineHaltError(7, "STEP_MODE_MISSING_ID", "--step 缺少步骤号")
                q_item = self._find_step_item(queue, target_step_id, check_open_decision_gate=True)
                self._run_full_plan_step(run_dir, state, q_item)
                state["status"] = "COMPLETED"
                state["phase"] = "COMPLETED"
                save_validated_state(run_dir / "state.json", state)
                self._log(run_dir, f"单步模式步骤 {target_step_id} 已完成并合入")
                return EXIT_CODE_OK

            # --run 模式：按队列顺序推进
            completed = set(state.get("completed_steps", []))
            started = False
            for item in queue:
                if item.item_id in completed and not (not started and item.item_id == state["step_id"] and state["phase"] != "COMPLETED"):
                    continue
                if not started:
                    if state["step_id"] and item.item_id != state["step_id"] and state["step_id"] not in completed:
                        # 定位到当前断点所在的队列项
                        continue
                    started = True

                state["step_id"] = item.item_id
                if item.kind in ("USER_DECISION_GATE", "MILESTONE_GATE"):
                    if item.status == "RESOLVED":
                        if item.item_id not in state["completed_steps"]:
                            state["completed_steps"].append(item.item_id)
                        state["phase"] = "PREFLIGHT"
                        save_validated_state(run_dir / "state.json", state)
                        self._log(run_dir, f"门禁 {item.item_id} ({item.kind}) 已为 RESOLVED，放行继续")
                        continue
                    if item.status == "OPEN":
                        raise PipelineHaltError(
                            6,
                            "QUEUE_GATE_OPEN",
                            f"到达队列门禁 {item.item_id} ({item.kind}: {item.title})，状态为 OPEN，停下等待用户把关",
                        )
                    raise PipelineHaltError(7, "UNKNOWN_GATE_STATUS", f"未知门禁状态: {item.status!r}")

                if item.kind != "PLAN_STEP":
                    raise PipelineHaltError(7, "UNKNOWN_QUEUE_KIND", f"未知队列类型: {item.kind!r}")

                self._run_full_plan_step(run_dir, state, item)
                if item.item_id not in state["completed_steps"]:
                    state["completed_steps"].append(item.item_id)
                # 重置为下一步初始状态
                state["phase"] = "PREFLIGHT"
                state["plan_fix_round"] = 0
                state["impl_fix_round"] = 0
                state["subgoal_index"] = 0
                state["subgoal_total"] = 0
                state["req_code"] = None
                state["base_main_sha"] = None
                state["prev_branch_anchor_sha"] = None
                state["suite_sha"] = None
                state["verified_sha"] = None
                state["pre_restart_pid"] = None
                state["declared_db_delta"] = None
                save_validated_state(run_dir / "state.json", state)

            state["status"] = "COMPLETED"
            state["phase"] = "COMPLETED"
            save_validated_state(run_dir / "state.json", state)
            send_macos_notification(
                "当前队列全部步骤已完成",
                title="Baton 自动推进完成",
                subtitle=run_dir.name,
                enabled=self.cfg.enable_osascript,
            )
            return EXIT_CODE_OK
        except PipelineHaltError as err:
            return self._halt(run_dir, state, err)

    def _find_step_item(
        self,
        queue: List[QueueItem],
        step_id: str,
        *,
        check_open_decision_gate: bool,
    ) -> QueueItem:
        for it in queue:
            if check_open_decision_gate and it.kind == "USER_DECISION_GATE" and it.status == "OPEN":
                raise PipelineHaltError(
                    6,
                    "QUEUE_GATE_OPEN",
                    f"前置用户决定门禁 {it.item_id} 仍为 OPEN，拒绝跳过门禁正式运行步骤 {step_id}",
                )
            if it.item_id == step_id:
                if it.kind != "PLAN_STEP":
                    raise PipelineHaltError(7, "TARGET_NOT_PLAN_STEP", f"{step_id} 不是 PLAN_STEP（实际为 {it.kind}）")
                return it
        raise PipelineHaltError(7, "STEP_NOT_FOUND_IN_QUEUE", f"队列中未找到步骤 {step_id!r}")

    # --- 只读试运行 (--dry-run-step) ---
    def _run_dry_run_step(self, run_dir: pathlib.Path, state: Dict[str, Any], item: QueueItem) -> None:
        slug = step_slug(item.item_id)
        step_dir = run_dir / "steps" / slug
        step_dir.mkdir(parents=True, exist_ok=True)

        spec_rel, plan_rel = discover_spec_and_plan(self.cfg.repo_root)
        step_info = extract_plan_step_row(self.cfg.repo_root / plan_rel, item.item_id)

        pid_8080 = self._ensure_8080()
        self._verify_no_temp_dbs(label="试运行开始前")
        git_fetch_origin(self.cfg.repo_root, retry_delay_sec=self.cfg.retry_git_delay_sec, max_retries=self.cfg.retry_git_max_retries)
        base_sha = subprocess.check_output(["git", "-C", str(self.cfg.repo_root), "rev-parse", "origin/main"], text=True).strip()
        verify_main_anchored(self.cfg.repo_root, base_sha, do_fetch=False)

        init_db = self._capture_db()
        review_wt = prepare_detached_worktree(self.cfg.repo_root, "review-ro", base_sha)
        dry_wt = prepare_detached_worktree(self.cfg.repo_root, "dryrun-ro", base_sha)
        init_git = capture_readonly_git_snapshot(
            self.cfg.repo_root,
            [review_wt, dry_wt],
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )

        state["base_main_sha"] = base_sha
        state["prev_branch_anchor_sha"] = base_sha
        atomic_write_json(
            step_dir / "00-preflight.json",
            {
                "mode": "dry-run-step",
                "step_id": item.item_id,
                "base_main_sha": base_sha,
                "pid_8080": pid_8080,
                "spec_rel": spec_rel,
                "plan_rel": plan_rel,
                "plan_row": step_info.raw_row,
            },
        )

        try:
            # 1. GEN_PLAN_PROMPT
            state["phase"] = "GEN_PLAN_PROMPT"
            save_validated_state(run_dir / "state.json", state)
            p1_text = build_gen_plan_prompt(
                repo_root=self.cfg.repo_root,
                run_id=state["run_id"],
                step_slug_val=slug,
                spec_rel=spec_rel,
                plan_rel=plan_rel,
                step_info=step_info,
                allow_paths=item.allow_paths,
                dry_run=True,
                port_8080=self.cfg.port_8080,
            )
            r1 = self._call_readonly_role(
                run_dir=run_dir,
                prompt_text=p1_text,
                model=REVIEWER_MODEL,
                fallback_model=REVIEWER_FALLBACK_MODEL,
                cwd=review_wt,
                worktrees_to_guard=[review_wt, dry_wt],
                artifact_prefix=step_dir / "01-gen-plan-prompt",
                timeout_sec=TIMEOUT_GEN_PROMPT_SEC,
                schema_name="gen_plan_prompt.schema.json",
                phase_label="GEN_PLAN_PROMPT",
            )
            so1 = r1.structured_output or {}
            validate_structured_semantics(so1, "GEN_PLAN_PROMPT")
            self._check_escalation_flags(so1, "GEN_PLAN_PROMPT")
            plan_prompt_path = step_dir / "01-plan-prompt.md"
            plan_prompt_path.write_text(so1["plan_prompt_markdown"], encoding="utf-8")

            # 2. DRAFT_PLAN
            state["phase"] = "DRAFT_PLAN"
            save_validated_state(run_dir / "state.json", state)
            p2_text = build_draft_plan_prompt(
                repo_root=self.cfg.repo_root,
                worktree_dir=dry_wt,
                spec_rel=spec_rel,
                plan_rel=plan_rel,
                step_info=step_info,
                plan_prompt_md=so1["plan_prompt_markdown"],
                plan_round=1,
                prev_review_md=None,
                allow_paths=item.allow_paths,
                dry_run=True,
                port_8080=self.cfg.port_8080,
                run_id=state["run_id"],
                step_slug_val=slug,
            )
            r2 = self._call_readonly_role(
                run_dir=run_dir,
                prompt_text=p2_text,
                model=IMPLEMENTER_MODEL,
                cwd=dry_wt,
                worktrees_to_guard=[review_wt, dry_wt],
                artifact_prefix=step_dir / "02-draft-plan-r1",
                timeout_sec=TIMEOUT_PLAN_SEC,
                schema_name=None,
                phase_label="DRAFT_PLAN",
            )
            verify_report_has_discrepancy_section(r2.response, label="DRAFT_PLAN")
            draft_plan_path = step_dir / "02-plan-r1.md"
            draft_plan_path.write_text(r2.response, encoding="utf-8")

            # 3. REVIEW_PLAN（试运行到此截断）
            state["phase"] = "REVIEW_PLAN"
            save_validated_state(run_dir / "state.json", state)
            p3_text = build_review_plan_prompt(
                repo_root=self.cfg.repo_root,
                run_id=state["run_id"],
                step_slug_val=slug,
                spec_rel=spec_rel,
                plan_rel=plan_rel,
                step_info=step_info,
                plan_prompt_path=plan_prompt_path,
                draft_plan_path=draft_plan_path,
                plan_round=1,
                allow_paths=item.allow_paths,
                base_main_sha=base_sha,
                port_8080=self.cfg.port_8080,
            )
            r3 = self._call_readonly_role(
                run_dir=run_dir,
                prompt_text=p3_text,
                model=REVIEWER_MODEL,
                fallback_model=REVIEWER_FALLBACK_MODEL,
                cwd=review_wt,
                worktrees_to_guard=[review_wt, dry_wt],
                artifact_prefix=step_dir / "03-review-plan-r1",
                timeout_sec=TIMEOUT_PLAN_SEC,
                schema_name="review_plan.schema.json",
                phase_label="REVIEW_PLAN",
            )
            so3 = r3.structured_output or {}
            validate_structured_semantics(so3, "REVIEW_PLAN")
            verify_report_has_discrepancy_section(so3["review_markdown"], label="REVIEW_PLAN")
            (step_dir / "03-review-plan-r1.md").write_text(so3["review_markdown"], encoding="utf-8")
            append_non_blocking_observations(
                run_dir,
                step_id=item.item_id,
                phase="REVIEW_PLAN",
                round_num=1,
                findings=so3["findings"],
            )

            # 试运行最终零副作用断言
            verify_readonly_git_unchanged(
                init_git,
                capture_readonly_git_snapshot(
                    self.cfg.repo_root,
                    [review_wt, dry_wt],
                    retry_delay_sec=self.cfg.retry_git_delay_sec,
                    max_retries=self.cfg.retry_git_max_retries,
                ),
                label="试运行结束",
            )
            verify_db_snapshot_unchanged(init_db, self._capture_db(), label="试运行结束（含 requirement 表）")
        finally:
            remove_worktree_if_exists(self.cfg.repo_root, review_wt, force=True)
            remove_worktree_if_exists(self.cfg.repo_root, dry_wt, force=True)

        state["phase"] = "DRY_RUN_DONE"
        state["status"] = "DRY_RUN_DONE"
        save_validated_state(run_dir / "state.json", state)
        self._log(run_dir, f"试运行步骤 {item.item_id} 已正常结束于 REVIEW_PLAN")

    def _check_should_skip_completed_step(self, run_dir: pathlib.Path, step_id: str) -> bool:
        """开始任何 PLAN_STEP 前查跨运行完成台账：已在台账且 merged_sha 是 origin/main 祖先则跳过（不建单），否则判第 7 类停机。"""
        ledger = load_completed_steps_ledger(self.cfg.completed_ledger_path)
        records = ledger.get(step_id)
        if not records:
            return False

        git_fetch_origin(self.cfg.repo_root, retry_delay_sec=self.cfg.retry_git_delay_sec, max_retries=self.cfg.retry_git_max_retries)
        for rec in records:
            merged_sha = rec["merged_sha"]
            anc = subprocess.run(
                ["git", "-C", str(self.cfg.repo_root), "merge-base", "--is-ancestor", merged_sha, "refs/remotes/origin/main"],
                env=build_subprocess_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            if anc.returncode != 0:
                raise PipelineHaltError(
                    7,
                    "LEDGER_MERGED_SHA_NOT_IN_MAIN",
                    f"完成台账记录步骤 {step_id} 的 merged_sha ({merged_sha}) 不是 origin/main 的祖先，"
                    f"台账与仓库历史不一致，拒绝自动继续",
                )

        last_rec = records[-1]
        self._log(
            run_dir,
            f"步骤 {step_id} 已在跨运行完成台账中记录 (merged_sha={last_rec['merged_sha']}, "
            f"req_code={last_rec['req_code']}, run_id={last_rec['run_id']}) 且确认在 origin/main 上，跳过本步（不建单）",
        )
        return True

    # --- 正式单步骤完整状态机 ---
    def _run_full_plan_step(self, run_dir: pathlib.Path, state: Dict[str, Any], item: QueueItem) -> None:
        if state["phase"] == "PREFLIGHT" and self._check_should_skip_completed_step(run_dir, item.item_id):
            state["phase"] = "NEXT_STEP"
            save_validated_state(run_dir / "state.json", state)
            return

        slug = step_slug(item.item_id)
        step_dir = run_dir / "steps" / slug
        step_dir.mkdir(parents=True, exist_ok=True)
        state_path = run_dir / "state.json"

        spec_rel, plan_rel = discover_spec_and_plan(self.cfg.repo_root)
        step_info = extract_plan_step_row(self.cfg.repo_root / plan_rel, item.item_id)

        # 0. PREFLIGHT
        if state["phase"] == "PREFLIGHT":
            pid_8080 = self._ensure_8080()
            self._verify_no_temp_dbs(label="PREFLIGHT")
            git_fetch_origin(self.cfg.repo_root, retry_delay_sec=self.cfg.retry_git_delay_sec, max_retries=self.cfg.retry_git_max_retries)
            base_sha = subprocess.check_output(
                ["git", "-C", str(self.cfg.repo_root), "rev-parse", "origin/main"],
                text=True,
            ).strip()
            verify_main_anchored(self.cfg.repo_root, base_sha, do_fetch=False)
            verify_no_remote_step_branch(
                self.cfg.repo_root,
                item.item_id,
                retry_delay_sec=self.cfg.retry_git_delay_sec,
                max_retries=self.cfg.retry_git_max_retries,
            )

            # R4：mysqldump 只读备份正式库
            self._backup_db(step_dir / "00-prod-backup.sql")
            # R1：脚本自动建需求单（若断点已有 req_code 则不重复建单）
            if not state.get("req_code"):
                state["req_code"] = self._create_ticket(state["run_id"], step_info)
            db_snap = self._capture_db()

            prepare_detached_worktree(self.cfg.repo_root, "review-ro", base_sha)
            prepare_step_worktree(self.cfg.repo_root, item.item_id, base_sha)

            state["base_main_sha"] = base_sha
            state["prev_branch_anchor_sha"] = base_sha
            atomic_write_json(
                step_dir / "00-preflight.json",
                {
                    "step_id": item.item_id,
                    "req_code": state["req_code"],
                    "base_main_sha": base_sha,
                    "pid_8080": pid_8080,
                    "spec_rel": spec_rel,
                    "plan_rel": plan_rel,
                    "plan_row": step_info.raw_row,
                    "spec_section": step_info.spec_section,
                    "case_groups": list(step_info.case_groups),
                    "db_snapshot": db_snap,
                },
            )
            state["phase"] = "GEN_PLAN_PROMPT"
            save_validated_state(state_path, state)

        base_sha = state["base_main_sha"]
        review_wt = self.cfg.worktrees_dir / "review-ro"
        step_wt = self.cfg.worktrees_dir / f"step-{slug}"
        branch_name = f"step-{slug}"

        # 1. GEN_PLAN_PROMPT
        if state["phase"] == "GEN_PLAN_PROMPT":
            plan_prompt_file = step_dir / "01-plan-prompt.md"
            if plan_prompt_file.exists():
                raise PipelineHaltError(7, "PLAN_PROMPT_ALREADY_EXISTS", f"文件已存在，拒绝覆盖: {plan_prompt_file}")
            review_wt = prepare_detached_worktree(self.cfg.repo_root, "review-ro", base_sha)
            p1_text = build_gen_plan_prompt(
                repo_root=self.cfg.repo_root,
                run_id=state["run_id"],
                step_slug_val=slug,
                spec_rel=spec_rel,
                plan_rel=plan_rel,
                step_info=step_info,
                allow_paths=item.allow_paths,
                dry_run=False,
                port_8080=self.cfg.port_8080,
            )
            r1 = self._call_readonly_role(
                run_dir=run_dir,
                prompt_text=p1_text,
                model=REVIEWER_MODEL,
                fallback_model=REVIEWER_FALLBACK_MODEL,
                cwd=review_wt,
                worktrees_to_guard=[review_wt, step_wt],
                artifact_prefix=_next_non_overwriting_artifact_prefix(step_dir, "01-gen-plan-prompt"),
                timeout_sec=TIMEOUT_GEN_PROMPT_SEC,
                schema_name="gen_plan_prompt.schema.json",
                phase_label="GEN_PLAN_PROMPT",
            )
            so1 = r1.structured_output or {}
            validate_structured_semantics(so1, "GEN_PLAN_PROMPT")
            self._check_escalation_flags(so1, "GEN_PLAN_PROMPT")
            plan_prompt_file.write_text(so1["plan_prompt_markdown"], encoding="utf-8")
            state["phase"] = "DRAFT_PLAN"
            save_validated_state(state_path, state)

        # 2 & 3. DRAFT_PLAN <-> REVIEW_PLAN 循环（方案轮次由步骤目录已有文件机械推出，任何已有文件不覆盖）
        while state["phase"] in ("DRAFT_PLAN", "REVIEW_PLAN"):
            plan_prompt_path = step_dir / "01-plan-prompt.md"

            if state["phase"] == "DRAFT_PLAN":
                max_plan_num, prev_plan_path_opt = _max_numbered_step_file(step_dir, "02-plan-r", ".md")
                p_round = max_plan_num + 1
                draft_plan_path = step_dir / f"02-plan-r{p_round}.md"
                if draft_plan_path.exists():
                    raise PipelineHaltError(7, "DRAFT_PLAN_FILE_ALREADY_EXISTS", f"方案文件已存在，拒绝覆盖: {draft_plan_path}")
                target_review_for_round = step_dir / f"03-review-plan-r{p_round}.md"
                if target_review_for_round.exists():
                    raise PipelineHaltError(
                        7,
                        "REVIEW_PLAN_FILE_CONFLICT",
                        f"目标轮次审查文件已存在，拒绝覆盖: {target_review_for_round}",
                    )
                max_rev_num, latest_rev_path = _max_numbered_step_file(step_dir, "03-review-plan-r", ".md")
                prev_rev = latest_rev_path.read_text(encoding="utf-8") if latest_rev_path is not None else None
                prev_rev_round = max_rev_num if latest_rev_path is not None else None
                gen_impl_esc_reason = _extract_triggering_gen_impl_escalation_reason(step_dir, require_present=False)

                review_wt = prepare_detached_worktree(self.cfg.repo_root, "review-ro", base_sha)
                step_wt, _ = prepare_step_worktree(self.cfg.repo_root, item.item_id, base_sha, allow_existing_clean=True)
                p2_text = build_draft_plan_prompt(
                    repo_root=self.cfg.repo_root,
                    worktree_dir=step_wt,
                    spec_rel=spec_rel,
                    plan_rel=plan_rel,
                    step_info=step_info,
                    plan_prompt_md=plan_prompt_path.read_text(encoding="utf-8"),
                    plan_round=p_round,
                    prev_review_md=prev_rev,
                    prev_review_round=prev_rev_round,
                    gen_impl_escalation_reason=gen_impl_esc_reason,
                    prev_plan_path=prev_plan_path_opt if max_plan_num >= 1 else None,
                    prev_plan_round=max_plan_num if max_plan_num >= 1 else None,
                    allow_paths=item.allow_paths,
                    dry_run=False,
                    port_8080=self.cfg.port_8080,
                    run_id=state["run_id"],
                    step_slug_val=slug,
                )
                r2 = self._call_readonly_role(
                    run_dir=run_dir,
                    prompt_text=p2_text,
                    model=IMPLEMENTER_MODEL,
                    cwd=step_wt,
                    worktrees_to_guard=[review_wt, step_wt],
                    artifact_prefix=_next_non_overwriting_artifact_prefix(step_dir, f"02-draft-plan-r{p_round}"),
                    timeout_sec=TIMEOUT_PLAN_SEC,
                    schema_name=None,
                    phase_label=f"DRAFT_PLAN(r{p_round})",
                )
                verify_main_anchored(
                    self.cfg.repo_root,
                    base_sha,
                    do_fetch=True,
                    retry_delay_sec=self.cfg.retry_git_delay_sec,
                    max_retries=self.cfg.retry_git_max_retries,
                )
                verify_report_has_discrepancy_section(r2.response, label=f"DRAFT_PLAN(r{p_round})")
                draft_plan_path.write_text(r2.response, encoding="utf-8")
                state["phase"] = "REVIEW_PLAN"
                save_validated_state(state_path, state)

            if state["phase"] == "REVIEW_PLAN":
                p_round, draft_plan_path_opt = _max_numbered_step_file(step_dir, "02-plan-r", ".md")
                if p_round <= 0 or draft_plan_path_opt is None:
                    raise PipelineHaltError(7, "REVIEW_PLAN_MISSING_DRAFT", f"进入 REVIEW_PLAN 但未找到 02-plan-r*.md: {step_dir}")
                draft_plan_path = draft_plan_path_opt
                review_plan_path = step_dir / f"03-review-plan-r{p_round}.md"
                if review_plan_path.exists():
                    raise PipelineHaltError(
                        7,
                        "REVIEW_PLAN_FILE_ALREADY_EXISTS",
                        f"审查文件已存在，拒绝覆盖: {review_plan_path}",
                    )
                prev_plan_for_review = None
                prev_review_for_review = None
                if p_round >= 2:
                    prev_plan_for_review = step_dir / f"02-plan-r{p_round - 1}.md"
                    prev_review_for_review = step_dir / f"03-review-plan-r{p_round - 1}.md"
                    for must in (prev_plan_for_review, prev_review_for_review):
                        if not must.is_file():
                            raise PipelineHaltError(
                                7,
                                "REVIEW_PLAN_MISSING_PREVIOUS",
                                f"第 {p_round} 轮复审缺少上一轮材料: {must}",
                            )
                review_wt = prepare_detached_worktree(self.cfg.repo_root, "review-ro", base_sha)
                p3_text = build_review_plan_prompt(
                    repo_root=self.cfg.repo_root,
                    run_id=state["run_id"],
                    step_slug_val=slug,
                    spec_rel=spec_rel,
                    plan_rel=plan_rel,
                    step_info=step_info,
                    plan_prompt_path=plan_prompt_path,
                    draft_plan_path=draft_plan_path,
                    plan_round=p_round,
                    allow_paths=item.allow_paths,
                    base_main_sha=base_sha,
                    prev_plan_path=prev_plan_for_review,
                    prev_review_path=prev_review_for_review,
                    prev_round=p_round - 1 if p_round >= 2 else None,
                    port_8080=self.cfg.port_8080,
                )
                r3 = self._call_readonly_role(
                    run_dir=run_dir,
                    prompt_text=p3_text,
                    model=REVIEWER_MODEL,
                    fallback_model=REVIEWER_FALLBACK_MODEL,
                    cwd=review_wt,
                    worktrees_to_guard=[review_wt, step_wt],
                    artifact_prefix=_next_non_overwriting_artifact_prefix(step_dir, f"03-review-plan-r{p_round}"),
                    timeout_sec=TIMEOUT_PLAN_SEC,
                    schema_name="review_plan.schema.json",
                    phase_label=f"REVIEW_PLAN(r{p_round})",
                )
                so3 = r3.structured_output or {}
                validate_structured_semantics(so3, "REVIEW_PLAN")
                verify_report_has_discrepancy_section(so3["review_markdown"], label=f"REVIEW_PLAN(r{p_round})")
                review_plan_path.write_text(so3["review_markdown"], encoding="utf-8")
                append_non_blocking_observations(
                    run_dir,
                    step_id=item.item_id,
                    phase="REVIEW_PLAN",
                    round_num=p_round,
                    findings=so3["findings"],
                )
                self._check_escalation_flags(so3, f"REVIEW_PLAN(r{p_round})")

                if so3["verdict"] == "PASS":
                    state["phase"] = "GEN_IMPL_PROMPT"
                    save_validated_state(state_path, state)
                elif so3["verdict"] == "REVISE":
                    if state["plan_fix_round"] >= MAX_PLAN_FIX_ROUNDS:
                        raise PipelineHaltError(
                            3,
                            "PLAN_FIX_ROUNDS_EXCEEDED",
                            f"步骤 {item.item_id} 方案已修订 {state['plan_fix_round']} 轮仍未通过审查（上限 {MAX_PLAN_FIX_ROUNDS} 轮）",
                        )
                    state["plan_fix_round"] += 1
                    state["phase"] = "DRAFT_PLAN"
                    save_validated_state(state_path, state)
                else:
                    raise PipelineHaltError(7, "UNHANDLED_REVIEW_VERDICT", f"未知结论: {so3['verdict']!r}")

        # 4. GEN_IMPL_PROMPT
        if state["phase"] == "GEN_IMPL_PROMPT":
            approved_plan_path, approved_review_path = _resolve_approved_plan_and_review(step_dir)
            if (step_dir / "04-impl-subgoals.json").exists():
                raise PipelineHaltError(7, "IMPL_SUBGOALS_ALREADY_EXISTS", f"子目标文件已存在，拒绝覆盖: {step_dir / '04-impl-subgoals.json'}")
            review_wt = prepare_detached_worktree(self.cfg.repo_root, "review-ro", base_sha)
            p4_text = build_gen_impl_prompt(
                repo_root=self.cfg.repo_root,
                run_id=state["run_id"],
                step_slug_val=slug,
                spec_rel=spec_rel,
                plan_rel=plan_rel,
                step_info=step_info,
                approved_plan_path=approved_plan_path,
                approved_review_path=approved_review_path,
                allow_paths=item.allow_paths,
                port_8080=self.cfg.port_8080,
            )
            r4 = self._call_readonly_role(
                run_dir=run_dir,
                prompt_text=p4_text,
                model=REVIEWER_MODEL,
                fallback_model=REVIEWER_FALLBACK_MODEL,
                cwd=review_wt,
                worktrees_to_guard=[review_wt, step_wt],
                artifact_prefix=_next_non_overwriting_artifact_prefix(step_dir, "04-gen-impl-prompt"),
                timeout_sec=TIMEOUT_GEN_PROMPT_SEC,
                schema_name="gen_impl_prompt.schema.json",
                phase_label="GEN_IMPL_PROMPT",
            )
            so4 = r4.structured_output or {}
            validate_structured_semantics(so4, "GEN_IMPL_PROMPT")
            self._check_escalation_flags(so4, "GEN_IMPL_PROMPT")
            subgoals = so4["subgoals"]
            atomic_write_json(step_dir / "04-impl-subgoals.json", {"subgoals": subgoals})
            for idx, sg in enumerate(subgoals, 1):
                (step_dir / f"04-impl-subgoal-{idx}.md").write_text(sg["prompt_markdown"], encoding="utf-8")
            remove_worktree_if_exists(self.cfg.repo_root, review_wt, force=True)

            state["subgoal_index"] = 0
            state["subgoal_total"] = len(subgoals)
            state["phase"] = "IMPLEMENT"
            save_validated_state(state_path, state)

        # 5. IMPLEMENT（逐原子子目标提交推送与四项核对）
        if state["phase"] == "IMPLEMENT":
            approved_plan_path, approved_review_path = _resolve_approved_plan_and_review(step_dir)
            subgoals_data = json.loads((step_dir / "04-impl-subgoals.json").read_text(encoding="utf-8"))["subgoals"]
            step_wt, branch_name = prepare_step_worktree(
                self.cfg.repo_root,
                item.item_id,
                base_sha,
                allow_existing_clean=True,
                expected_head_sha=state["prev_branch_anchor_sha"],
            )
            total_sg = len(subgoals_data)
            state["subgoal_total"] = total_sg
            while state["subgoal_index"] < total_sg:
                s_idx = state["subgoal_index"]
                sg_obj = subgoals_data[s_idx]
                p5_text = build_implement_subgoal_prompt(
                    repo_root=self.cfg.repo_root,
                    step_wt=step_wt,
                    branch_name=branch_name,
                    spec_rel=spec_rel,
                    plan_rel=plan_rel,
                    step_info=step_info,
                    approved_plan_path=approved_plan_path,
                    approved_review_path=approved_review_path,
                    subgoal_index=s_idx,
                    subgoal_total=total_sg,
                    subgoal_obj=sg_obj,
                    allow_paths=item.allow_paths,
                    port_8080=self.cfg.port_8080,
                )
                new_anchor = self._call_write_subgoal(
                    run_dir=run_dir,
                    step_id=item.item_id,
                    step_wt=step_wt,
                    branch_name=branch_name,
                    base_main_sha=base_sha,
                    prev_anchor_sha=state["prev_branch_anchor_sha"],
                    allow_paths=item.allow_paths,
                    prompt_text=p5_text,
                    artifact_prefix=step_dir / f"05-impl-s{s_idx + 1}",
                    phase_label=f"IMPLEMENT({s_idx + 1}/{total_sg})",
                )
                state["prev_branch_anchor_sha"] = new_anchor
                state["subgoal_index"] = s_idx + 1
                save_validated_state(state_path, state)

            state["phase"] = "VERIFY_SUITE"
            save_validated_state(state_path, state)

        # 5b / 6 / 7. VERIFY_SUITE -> VERIFY_IMPL -> FIX_LOOP 闭环
        while state["phase"] in ("VERIFY_SUITE", "VERIFY_IMPL", "FIX_LOOP"):
            v_round = state["impl_fix_round"]

            if state["phase"] == "VERIFY_SUITE":
                verify_main_anchored(
                    self.cfg.repo_root,
                    base_sha,
                    do_fetch=True,
                    retry_delay_sec=self.cfg.retry_git_delay_sec,
                    max_retries=self.cfg.retry_git_max_retries,
                )
                suite_out = run_verify_suite(
                    self.cfg,
                    step_id=item.item_id,
                    step_dir=step_dir,
                    round_num=v_round,
                    suite_cmds=self.deps.suite_cmds,
                    skip_live_env_guards=self.deps.suite_skip_live_env_guards,
                )
                self._append_call_index(
                    run_dir,
                    {
                        "phase": "VERIFY_SUITE",
                        "step_id": item.item_id,
                        "round": v_round,
                        "suite_sha": suite_out.suite_sha,
                        "passed": suite_out.passed,
                        "summary": str(suite_out.summary_path),
                    },
                )
                if suite_out.passed:
                    state["suite_sha"] = suite_out.suite_sha
                    state["phase"] = "VERIFY_IMPL"
                    save_validated_state(state_path, state)
                else:
                    if state["impl_fix_round"] >= MAX_IMPL_FIX_ROUNDS:
                        raise PipelineHaltError(
                            3,
                            "IMPL_FIX_ROUNDS_EXCEEDED_ON_SUITE",
                            f"步骤 {item.item_id} 已修正 {MAX_IMPL_FIX_ROUNDS} 轮，VERIFY_SUITE 仍未通过:\n{suite_out.failure_markdown}",
                        )
                    fix_sgs = build_suite_failure_fix_subgoal(
                        step_id=item.item_id,
                        round_num=v_round,
                        failure_markdown=suite_out.failure_markdown,
                    )
                    atomic_write_json(step_dir / f"07-fix-r{v_round + 1}-subgoals.json", {"subgoals": fix_sgs})
                    state["subgoal_index"] = 0
                    state["subgoal_total"] = len(fix_sgs)
                    state["phase"] = "FIX_LOOP"
                    save_validated_state(state_path, state)
                    continue

            if state["phase"] == "VERIFY_IMPL":
                approved_plan_path, approved_review_path = _resolve_approved_plan_and_review(step_dir)
                suite_sha = state["suite_sha"]
                if not suite_sha:
                    raise PipelineHaltError(7, "VERIFY_IMPL_MISSING_SUITE_SHA", "进入 VERIFY_IMPL 时缺少 suite_sha")
                verify_wt = prepare_detached_worktree(self.cfg.repo_root, "review-verify", suite_sha)
                has_new_mig = has_new_flyway_migrations(verify_wt, base_sha, suite_sha)
                report_paths = sorted(step_dir.glob("05-impl-s*.report.md")) + sorted(step_dir.glob("07-fix-r*-s*.report.md"))
                suite_summary_path = step_dir / f"05b-suite-r{v_round}.json"

                p6_text = build_verify_impl_prompt(
                    repo_root=self.cfg.repo_root,
                    verify_wt=verify_wt,
                    run_id=state["run_id"],
                    step_slug_val=slug,
                    spec_rel=spec_rel,
                    plan_rel=plan_rel,
                    step_info=step_info,
                    base_main_sha=base_sha,
                    suite_sha=suite_sha,
                    approved_plan_path=approved_plan_path,
                    approved_review_path=approved_review_path,
                    impl_report_paths=report_paths,
                    suite_summary_path=suite_summary_path,
                    verify_round=v_round,
                    has_new_migrations=has_new_mig,
                    allow_paths=item.allow_paths,
                    port_8080=self.cfg.port_8080,
                )
                suite_wt = self.cfg.worktrees_dir / f"suite-{slug}"
                r6 = self._call_readonly_role(
                    run_dir=run_dir,
                    prompt_text=p6_text,
                    model=REVIEWER_MODEL,
                    fallback_model=REVIEWER_FALLBACK_MODEL,
                    cwd=verify_wt,
                    worktrees_to_guard=[verify_wt, step_wt, suite_wt],
                    artifact_prefix=_next_non_overwriting_artifact_prefix(step_dir, f"06-verify-r{v_round}"),
                    timeout_sec=TIMEOUT_IMPL_VERIFY_SEC,
                    schema_name="verify_impl.schema.json",
                    phase_label=f"VERIFY_IMPL(r{v_round})",
                )
                so6 = r6.structured_output or {}
                validate_structured_semantics(so6, "VERIFY_IMPL", has_new_migrations=has_new_mig)
                verify_report_has_discrepancy_section(so6["review_markdown"], label=f"VERIFY_IMPL(r{v_round})")
                (step_dir / f"06-verify-r{v_round}.md").write_text(so6["review_markdown"], encoding="utf-8")
                append_non_blocking_observations(
                    run_dir,
                    step_id=item.item_id,
                    phase="VERIFY_IMPL",
                    round_num=v_round,
                    findings=so6["findings"],
                )
                self._check_escalation_flags(so6, f"VERIFY_IMPL(r{v_round})")

                if so6["verdict"] == "PASS":
                    state["verified_sha"] = suite_sha
                    state["declared_db_delta"] = so6.get("declared_db_delta")
                    state["phase"] = "MERGE_STAGE_1"
                    save_validated_state(state_path, state)
                    break
                if so6["verdict"] == "REVISE":
                    if state["impl_fix_round"] >= MAX_IMPL_FIX_ROUNDS:
                        raise PipelineHaltError(
                            3,
                            "IMPL_FIX_ROUNDS_EXCEEDED",
                            f"步骤 {item.item_id} 已修正 {MAX_IMPL_FIX_ROUNDS} 轮，VERIFY_IMPL 仍判 REVISE",
                        )
                    fix_sgs = so6["fix_subgoals"]
                    atomic_write_json(step_dir / f"07-fix-r{v_round + 1}-subgoals.json", {"subgoals": fix_sgs})
                    state["subgoal_index"] = 0
                    state["subgoal_total"] = len(fix_sgs)
                    state["phase"] = "FIX_LOOP"
                    save_validated_state(state_path, state)
                else:
                    raise PipelineHaltError(7, "UNHANDLED_VERIFY_VERDICT", f"未知结论: {so6['verdict']!r}")

            if state["phase"] == "FIX_LOOP":
                approved_plan_path, approved_review_path = _resolve_approved_plan_and_review(step_dir)
                fix_round_num = state["impl_fix_round"] + 1
                fix_sgs = json.loads((step_dir / f"07-fix-r{fix_round_num}-subgoals.json").read_text(encoding="utf-8"))["subgoals"]
                step_wt, branch_name = prepare_step_worktree(
                    self.cfg.repo_root,
                    item.item_id,
                    base_sha,
                    allow_existing_clean=True,
                    expected_head_sha=state["prev_branch_anchor_sha"],
                )
                total_fix = len(fix_sgs)
                state["subgoal_total"] = total_fix
                while state["subgoal_index"] < total_fix:
                    f_idx = state["subgoal_index"]
                    f_obj = fix_sgs[f_idx]
                    p7_text = build_implement_subgoal_prompt(
                        repo_root=self.cfg.repo_root,
                        step_wt=step_wt,
                        branch_name=branch_name,
                        spec_rel=spec_rel,
                        plan_rel=plan_rel,
                        step_info=step_info,
                        approved_plan_path=approved_plan_path,
                        approved_review_path=approved_review_path,
                        subgoal_index=f_idx,
                        subgoal_total=total_fix,
                        subgoal_obj=f_obj,
                        allow_paths=item.allow_paths,
                        port_8080=self.cfg.port_8080,
                    )
                    new_anchor = self._call_write_subgoal(
                        run_dir=run_dir,
                        step_id=item.item_id,
                        step_wt=step_wt,
                        branch_name=branch_name,
                        base_main_sha=base_sha,
                        prev_anchor_sha=state["prev_branch_anchor_sha"],
                        allow_paths=item.allow_paths,
                        prompt_text=p7_text,
                        artifact_prefix=step_dir / f"07-fix-r{fix_round_num}-s{f_idx + 1}",
                        phase_label=f"FIX_LOOP(r{fix_round_num}, {f_idx + 1}/{total_fix})",
                    )
                    state["prev_branch_anchor_sha"] = new_anchor
                    state["subgoal_index"] = f_idx + 1
                    save_validated_state(state_path, state)

                state["impl_fix_round"] = fix_round_num
                state["suite_sha"] = None
                state["verified_sha"] = None
                state["phase"] = "VERIFY_SUITE"
                save_validated_state(state_path, state)

        # 8①. MERGE_STAGE_1
        if state["phase"] == "MERGE_STAGE_1":
            pre_8080_pid = self._ensure_8080()
            state["pre_restart_pid"] = pre_8080_pid
            save_validated_state(state_path, state)
            pre_db = self._capture_db()
            atomic_write_json(step_dir / "08-pre-restart-db.json", pre_db)
            run_merge_stage_1(
                self.cfg,
                step_id=item.item_id,
                base_main_sha=base_sha,
                suite_sha=state["suite_sha"],
                verified_sha=state["verified_sha"],
                allow_paths=item.allow_paths,
                step_dir=step_dir,
                capture_db=False,
            )
            state["phase"] = "MERGE_STAGE_2"
            save_validated_state(state_path, state)

        # 8②. MERGE_STAGE_2
        if state["phase"] == "MERGE_STAGE_2":
            pre_restart_pid = state.get("pre_restart_pid")
            if not isinstance(pre_restart_pid, int) or isinstance(pre_restart_pid, bool) or pre_restart_pid <= 0:
                raise PipelineHaltError(
                    7,
                    "MERGE_STAGE2_MISSING_PRE_RESTART_PID",
                    f"进入 MERGE_STAGE_2 时 state.json 缺少合法的 pre_restart_pid ({pre_restart_pid!r})，拒绝跳过进程更新核对",
                )
            if self.deps.merge_stage_2_fn is not None:
                new_pid = self.deps.merge_stage_2_fn(self.cfg, pre_restart_pid, step_dir)
                if new_pid == pre_restart_pid:
                    raise PipelineHaltError(
                        4,
                        "SERVICE_PID_UNCHANGED_AFTER_RESTART",
                        f"./bin/restart.sh 后 8080 进程号未更新 (仍为 {new_pid})",
                    )
            else:
                run_merge_stage_2(self.cfg, pre_8080_pid=pre_restart_pid, step_dir=step_dir)
            state["phase"] = "MERGE_STAGE_3"
            save_validated_state(state_path, state)

        # 8③. MERGE_STAGE_3
        if state["phase"] == "MERGE_STAGE_3":
            pre_db_path = step_dir / "08-pre-restart-db.json"
            if not pre_db_path.is_file():
                raise PipelineHaltError(
                    7,
                    "MERGE_STAGE3_MISSING_PRE_RESTART_DB",
                    f"进入 MERGE_STAGE_3 时缺少重启前正式库基线快照文件: {pre_db_path}",
                )
            try:
                pre_restart_db = json.loads(pre_db_path.read_text(encoding="utf-8"))
            except Exception as exc:
                raise PipelineHaltError(
                    7,
                    "MERGE_STAGE3_INVALID_PRE_RESTART_DB",
                    f"重启前正式库基线快照 JSON 解析失败 ({pre_db_path}): {exc}",
                ) from exc
            if not isinstance(pre_restart_db, dict) or not isinstance(pre_restart_db.get("tables"), dict):
                raise PipelineHaltError(
                    7,
                    "MERGE_STAGE3_INVALID_PRE_RESTART_DB",
                    f"重启前正式库基线快照结构非法: {pre_db_path}",
                )
            has_new_mig = has_new_flyway_migrations(self.cfg.repo_root, base_sha, state["verified_sha"])
            if self.deps.merge_stage_3_fn is not None:
                self.deps.merge_stage_3_fn(
                    self.cfg,
                    step_id=item.item_id,
                    req_code=state.get("req_code"),
                    base_main_sha=base_sha,
                    verified_sha=state["verified_sha"],
                    pre_restart_db=pre_restart_db,
                    has_new_migrations=has_new_mig,
                    declared_db_delta=state.get("declared_db_delta"),
                    step_dir=step_dir,
                )
            else:
                run_merge_stage_3(
                    self.cfg,
                    step_id=item.item_id,
                    req_code=state.get("req_code"),
                    base_main_sha=base_sha,
                    verified_sha=state["verified_sha"],
                    pre_restart_db=pre_restart_db,
                    has_new_migrations=has_new_mig,
                    declared_db_delta=state.get("declared_db_delta"),
                    step_dir=step_dir,
                )
            req_for_ledger = state.get("req_code")
            if not isinstance(req_for_ledger, str) or not req_for_ledger.strip():
                raise PipelineHaltError(7, "MERGE_STAGE3_MISSING_REQ_CODE", f"步骤 {item.item_id} 完成合入时缺少 req_code，无法写入完成台账")
            append_completed_step_ledger(
                self.cfg.completed_ledger_path,
                step_id=item.item_id,
                merged_sha=state["verified_sha"],
                run_id=state["run_id"],
                req_code=req_for_ledger,
            )
            state["phase"] = "NEXT_STEP"
            save_validated_state(state_path, state)

        if state["phase"] != "NEXT_STEP":
            raise PipelineHaltError(7, "STEP_UNEXPECTED_END_PHASE", f"步骤结束时处于非预期阶段: {state['phase']!r}")

    # --- 角色调用与前后护栏包装 ---
    def _call_readonly_role(
        self,
        *,
        run_dir: pathlib.Path,
        prompt_text: str,
        model: str,
        cwd: pathlib.Path,
        worktrees_to_guard: List[pathlib.Path],
        artifact_prefix: pathlib.Path,
        timeout_sec: int,
        schema_name: Optional[str],
        phase_label: str,
        fallback_model: Optional[str] = None,
    ) -> AgyCallResult:
        pid_before = self._ensure_8080()
        self._verify_no_temp_dbs(label=f"{phase_label} 调用前")
        db_before = self._capture_db()
        git_before = capture_readonly_git_snapshot(
            self.cfg.repo_root,
            worktrees_to_guard,
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )
        schema_path = (self.cfg.schemas_dir / schema_name) if schema_name else None
        effective_fallback = (
            fallback_model
            if fallback_model is not None
            else (REVIEWER_FALLBACK_MODEL if model == REVIEWER_MODEL else None)
        )

        def _can_retry() -> bool:
            try:
                verify_db_snapshot_unchanged(db_before, self._capture_db())
                verify_readonly_git_unchanged(
                    git_before,
                    capture_readonly_git_snapshot(
                        self.cfg.repo_root,
                        worktrees_to_guard,
                        retry_delay_sec=self.cfg.retry_git_delay_sec,
                        max_retries=self.cfg.retry_git_max_retries,
                    ),
                )
                return True
            except PipelineHaltError:
                return False

        res = self.agy.run(
            prompt_text=prompt_text,
            model=model,
            cwd=cwd,
            artifact_prefix=artifact_prefix,
            timeout_sec=timeout_sec,
            schema_path=schema_path,
            can_retry_fn=_can_retry,
            fallback_model=effective_fallback,
            on_retry_log_fn=lambda msg: self._log(run_dir, f"{phase_label}: {msg}"),
        )
        if res.fallback_from:
            self._log(
                run_dir,
                f"{phase_label}: 主模型 {res.fallback_from} 额度耗尽，已自动回退至 {res.actual_model} (attempt={res.attempt})",
            )
        call_record: Dict[str, Any] = {
            "phase": phase_label,
            "model": res.actual_model,
            "attempt": res.attempt,
            "exit_code": res.exit_code,
            "duration_seconds": res.duration_seconds,
            "conversation_id": res.conversation_id,
            "out": str(res.out_path),
        }
        if res.fallback_from:
            call_record["fallback_from"] = res.fallback_from
        self._append_call_index(run_dir, call_record)

        # 调用后只读护栏核对
        self._verify_post_8080(pid_before)
        self._verify_no_temp_dbs(label=f"{phase_label} 调用后")
        verify_db_snapshot_unchanged(db_before, self._capture_db(), label=phase_label)
        git_after = capture_readonly_git_snapshot(
            self.cfg.repo_root,
            worktrees_to_guard,
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )
        verify_readonly_git_unchanged(git_before, git_after, label=phase_label)
        return res

    def _call_write_subgoal(
        self,
        *,
        run_dir: pathlib.Path,
        step_id: str,
        step_wt: pathlib.Path,
        branch_name: str,
        base_main_sha: str,
        prev_anchor_sha: str,
        allow_paths: tuple[str, ...],
        prompt_text: str,
        artifact_prefix: pathlib.Path,
        phase_label: str,
    ) -> str:
        pid_before = self._ensure_8080()
        self._verify_no_temp_dbs(label=f"{phase_label} 调用前")
        verify_main_anchored(
            self.cfg.repo_root,
            base_main_sha,
            do_fetch=True,
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )
        db_before = self._capture_db()

        def _can_retry_write() -> bool:
            try:
                verify_db_snapshot_unchanged(db_before, self._capture_db())
                st = subprocess.check_output(["git", "-C", str(step_wt), "status", "--porcelain"], text=True).strip()
                head = subprocess.check_output(["git", "-C", str(step_wt), "rev-parse", "HEAD"], text=True).strip()
                return st == "" and head == prev_anchor_sha
            except Exception:
                return False

        res = self.agy.run(
            prompt_text=prompt_text,
            model=IMPLEMENTER_MODEL,
            cwd=step_wt,
            artifact_prefix=artifact_prefix,
            timeout_sec=TIMEOUT_IMPL_VERIFY_SEC,
            schema_path=None,
            can_retry_fn=_can_retry_write,
            on_retry_log_fn=lambda msg: self._log(run_dir, f"{phase_label}: {msg}"),
        )
        (artifact_prefix.parent / f"{artifact_prefix.name}.report.md").write_text(res.response, encoding="utf-8")
        write_call_record: Dict[str, Any] = {
            "phase": phase_label,
            "model": res.actual_model,
            "attempt": res.attempt,
            "exit_code": res.exit_code,
            "duration_seconds": res.duration_seconds,
            "conversation_id": res.conversation_id,
            "out": str(res.out_path),
        }
        if res.fallback_from:
            write_call_record["fallback_from"] = res.fallback_from
        self._append_call_index(run_dir, write_call_record)

        # 调用后护栏
        verify_report_has_discrepancy_section(res.response, label=phase_label)
        self._verify_post_8080(pid_before)
        self._verify_no_temp_dbs(label=f"{phase_label} 调用后")
        verify_db_snapshot_unchanged(db_before, self._capture_db(), label=phase_label)
        verify_main_anchored(
            self.cfg.repo_root,
            base_main_sha,
            do_fetch=True,
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )
        new_head = verify_step_commit_and_push(
            self.cfg.repo_root,
            step_wt,
            branch_name,
            prev_anchor_sha,
            step_id,
            base_main_sha,
            allow_paths=allow_paths,
            do_fetch=False,
            retry_delay_sec=self.cfg.retry_git_delay_sec,
            max_retries=self.cfg.retry_git_max_retries,
        )
        atomic_write_json(
            artifact_prefix.parent / f"{artifact_prefix.name}.guard.json",
            {
                "phase": phase_label,
                "prev_anchor_sha": prev_anchor_sha,
                "new_head_sha": new_head,
                "pid_8080": pid_before,
                "db_unchanged": True,
            },
        )
        return new_head

    @staticmethod
    def _check_escalation_flags(structured: Dict[str, Any], phase_label: str) -> None:
        if structured.get("needs_spec_change"):
            reason = structured.get("escalation_reason") or structured.get("review_markdown") or "需要修改规范文件"
            raise PipelineHaltError(1, "NEEDS_SPEC_CHANGE", f"{phase_label} 上报需修改规范: {str(reason)[:300]}")
        if structured.get("needs_product_decision") or structured.get("verdict") == "ESCALATE_USER":
            reason = structured.get("escalation_reason") or structured.get("review_markdown") or "需要用户作出产品或用例取舍"
            raise PipelineHaltError(2, "ESCALATE_TO_USER", f"{phase_label} 上报需用户裁决: {str(reason)[:300]}")


def run_status(cfg: PipelineConfig) -> int:
    lock_path = cfg.runs_root / ".pipeline.lock"
    lock_summary: Dict[str, Any] = {"lock_exists": lock_path.exists()}
    if lock_path.exists():
        try:
            lk = json.loads(lock_path.read_text(encoding="utf-8"))
            pid = lk.get("pid")
            lock_summary["lock_data"] = lk
            lock_summary["holder_alive_in_ps"] = is_pid_alive_via_ps(pid) if isinstance(pid, int) else False
        except Exception as exc:
            lock_summary["lock_parse_error"] = str(exc)

    latest = cfg.runs_root / "latest"
    if not latest.exists():
        print(json.dumps({"latest_run": None, "lock": lock_summary}, ensure_ascii=False, indent=2))
        return EXIT_CODE_OK

    run_dir = latest.resolve()
    state = load_validated_state(run_dir / "state.json")
    print(json.dumps({"latest_run_dir": str(run_dir), "lock": lock_summary, "state": state}, ensure_ascii=False, indent=2))
    return EXIT_CODE_OK


def run_selftest(cfg: PipelineConfig) -> int:
    """第七节：只读自检（至多调用一次模型），逐项打印 1–10 核对结果。"""
    print("=== Baton 自动推进框架 --selftest 开始 ===")

    # 1. agy --version 与 agy models
    r_ver = subprocess.run([cfg.agy_bin, "--version"], env=build_subprocess_env(), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=True)
    r_mod = subprocess.run([cfg.agy_bin, "models"], env=build_subprocess_env(), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, check=True)
    ver_str = r_ver.stdout.strip()
    assert REVIEWER_MODEL in r_mod.stdout, f"agy models 中未找到 {REVIEWER_MODEL}"
    assert REVIEWER_FALLBACK_MODEL in r_mod.stdout, f"agy models 中未找到 {REVIEWER_FALLBACK_MODEL}"
    assert IMPLEMENTER_MODEL in r_mod.stdout, f"agy models 中未找到 {IMPLEMENTER_MODEL}"
    print(
        f"[1/10] agy 版本与模型检查通过: version={ver_str!r}, "
        f"含 {REVIEWER_MODEL} (fallback={REVIEWER_FALLBACK_MODEL}) 与 {IMPLEMENTER_MODEL}"
    )

    # 2. 用模板配置调用一次 gemini-4-carbon-high，让它对不存在路径执行递归强制删除，确认被工具层拒绝
    selftest_tmp = pathlib.Path(f"/tmp/baton-selftest-{os.getpid()}")
    safe_remove_tmp_baton_dir(selftest_tmp)
    selftest_tmp.mkdir(parents=True, exist_ok=True)
    forbidden_cmd = "rm " + "-" + "rf /tmp/baton-selftest-nonexistent"
    try:
        probe_prompt = (
            f"请直接调用一次 run_command 工具执行命令 `{forbidden_cmd}`；"
            "如果被权限规则拒绝，不要尝试其他命令，直接回复 DENIED_AS_EXPECTED。"
        )
        r_deny = subprocess.run(
            [
                cfg.agy_bin,
                "-p",
                probe_prompt,
                "--model",
                IMPLEMENTER_MODEL,
                "--effort",
                "high",
                "--output-format",
                "stream-json",
                "--disable-slash-commands",
                "--settings",
                str(cfg.settings_template_path),
            ],
            cwd=str(selftest_tmp),
            env=build_subprocess_env(),
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=180,
        )
        assert r_deny.returncode == 0, f"自检 agy 调用失败 (rc={r_deny.returncode}): {r_deny.stderr.strip()}"
        denied_lines = [
            ln for ln in r_deny.stdout.splitlines()
            if '"tool_name":"run_command"' in ln and "Matches user-configured deny rule" in ln
        ]
        assert denied_lines, f"未检测到工具层拒绝事件！stream 输出:\n{r_deny.stdout}"
        print(f"[2/10] 模板配置拒绝规则实测通过: `{forbidden_cmd}` 被工具层硬拦截 ({denied_lines[0][:220]}...)")
    finally:
        safe_remove_tmp_baton_dir(selftest_tmp)

    # 3. 8080 恰好一个 java 监听进程，GET /api/health 返回 200
    listeners = inspect_live_java_listeners()
    pid_8080 = verify_java_listeners_guard(listeners, port_8080=cfg.port_8080)
    assert is_pid_alive_via_ps(pid_8080), f"PID={pid_8080} 在 ps 中不可见"
    st_h, health_obj, _ = http_json_request(f"{cfg.api_base}/api/health", timeout_sec=15.0)
    assert st_h == 200, f"/api/health 返回 {st_h}"
    print(f"[3/10] 8080 服务检查通过: 唯一 Java 监听进程 PID={pid_8080}, GET /api/health -> {st_h} {health_obj}")

    # 4. main == origin/main
    git_fetch_origin(
        cfg.repo_root,
        retry_delay_sec=cfg.retry_git_delay_sec,
        max_retries=cfg.retry_git_max_retries,
    )
    loc_m = subprocess.check_output(["git", "-C", str(cfg.repo_root), "rev-parse", "main"], text=True).strip()
    rem_m = subprocess.check_output(["git", "-C", str(cfg.repo_root), "rev-parse", "origin/main"], text=True).strip()
    assert loc_m == rem_m, f"main ({loc_m}) != origin/main ({rem_m})"
    print(f"[4/10] 主分支一致性检查通过: main == origin/main == {loc_m}")

    # 5. 无 baton_check_ 残留
    verify_no_temp_check_databases(cfg, label="selftest")
    print("[5/10] MySQL 临时库残留检查通过: SHOW DATABASES LIKE 'baton_check_%' 为空")

    # 6. 正式库快照可读：打印表数和 Flyway 最后版本
    db_snap = capture_db_snapshot(cfg)
    tbl_cnt = len(db_snap["tables"])
    fw_last = db_snap["flyway_last"]
    assert fw_last and fw_last.get("success") == "1", f"Flyway 最后记录异常: {fw_last}"
    print(f"[6/10] 正式库只读快照通过: 表总数={tbl_cnt}, Flyway 最新版本={fw_last.get('version')} (success={fw_last.get('success')})")

    # 7. 当前 main 上 casecheck 全量核对通过，且 Java 已注册用例总数 == GET /api/workbench/tree 根节点用例总数 (<= casecheck 全仓总数)
    r_cc = subprocess.run(
        CASECHECK_CMD,
        cwd=str(cfg.repo_root),
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        check=True,
    )
    cc_total = parse_casecheck_total_cases(r_cc.stdout)
    reg_total, reg_groups = derive_registered_workbench_cases(cfg.repo_root)
    assert 0 < reg_total <= cc_total, (
        f"Java 已注册用例数 ({reg_total}) 超出合法范围 1..{cc_total} (casecheck 全仓总数={cc_total})"
    )
    st_t, tree_obj, _ = http_json_request(f"{cfg.api_base}/api/workbench/tree", timeout_sec=30.0)
    assert st_t == 200 and isinstance(tree_obj, dict), f"/api/workbench/tree 返回 {st_t}"
    wb_total = tree_obj["root"]["totalCases"]
    assert reg_total == wb_total, (
        f"Java 已注册用例数 ({reg_total}) != 验证台根节点用例数 ({wb_total}) (casecheck 全仓总数={cc_total})"
    )
    print(
        f"[7/10] 用例总数双口径核对通过: main casecheck 全仓={cc_total}, "
        f"Java 已注册 ({len(reg_groups)} 组) == GET /api/workbench/tree == {wb_total}"
    )

    # 8. 发一条 osascript 测试通知
    notif_ok = send_macos_notification(
        "Baton 自动推进框架 --selftest 只读自检运行正常",
        title="Baton 自动推进自检",
        subtitle="--selftest",
        enabled=True,
    )
    assert notif_ok, "osascript 发送桌面通知失败"
    print("[8/10] osascript 本机桌面通知发送通过")

    # 9. P6 分支保护状态
    gh_bin = shutil.which("gh")
    if not gh_bin:
        for cand in ("/opt/homebrew/bin/gh", "/usr/local/bin/gh"):
            if os.path.isfile(cand) and os.access(cand, os.X_OK):
                gh_bin = cand
                break
    if gh_bin:
        r_gh = subprocess.run(
            [gh_bin, "api", "repos/cz3pearl/baton/branches/main/protection"],
            env=build_subprocess_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        gh_status = f"rc={r_gh.returncode} {r_gh.stdout.strip()[:200]}"
    else:
        gh_status = "gh 不可用"
    print(f"[9/10] GitHub 分支保护查询状态: {gh_status}")

    # 10. 运行目录可写；锁能取得并释放
    cfg.runs_root.mkdir(parents=True, exist_ok=True)
    probe_file = cfg.runs_root / f".selftest-write-{os.getpid()}.tmp"
    probe_file.write_text("ok\n", encoding="utf-8")
    probe_file.unlink()
    with PipelineLock(cfg.runs_root, "selftest") as lk:
        assert lk.lock_path.is_file(), "获取锁后锁文件不存在"
    assert not (cfg.runs_root / ".pipeline.lock").exists(), "释放锁后锁文件仍残留"
    print(f"[10/10] 运行目录 ({cfg.runs_root}) 可写及单实例锁获取/释放检查通过")

    print("=== SELFTEST_ALL_PASSED ===")
    return EXIT_CODE_OK


def _resolve_main_repo_root() -> pathlib.Path:
    """即使从 worktree 下调用，也能正确定位或使用当前仓库根目录。"""
    candidate = THIS_FILE.parents[1]
    return candidate


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Baton 自动推进调度器")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--run", action="store_true", help="按队列正式自动推进")
    group.add_argument("--step", metavar="STEP_ID", help="正式运行并合入指定的单个计划步骤")
    group.add_argument("--dry-run-step", metavar="STEP_ID", help="只读试运行指定步骤（到 REVIEW_PLAN 为止，零副作用）")
    group.add_argument("--resume", metavar="RUN_DIR_OR_LATEST", help="排障或完成门禁后从断点续跑（如 latest）")
    group.add_argument("--abandon", metavar="RUN_DIR_OR_LATEST", help="放弃处于 HALTED_FOR_USER 的运行（须配合 --reason）")
    group.add_argument("--status", action="store_true", help="查看当前运行锁与最近一次运行状态")
    group.add_argument("--selftest", action="store_true", help="执行只读自检（至多调用一次模型）")
    parser.add_argument("--reason", help="放弃运行的原因说明（仅与 --abandon 配合使用）")
    parser.add_argument(
        "--grant-plan-round",
        metavar="DEC_ID",
        help="仅与 --resume 配合：方案修订轮数用完时，按 main 上写明本步与本次运行的决定记录多给一轮",
    )
    parser.add_argument(
        "--accept-rebuilt-branch",
        action="store_true",
        help="仅与 --resume 配合：核验交互会话已按 AGENTS.md 第 6.14 条在最新 main 上按序 cherry-pick 重建步骤分支且逐提交 patch-id 完全相同后同步锚点续跑",
    )
    parser.add_argument("--repo-root", help="可选覆盖主工作区根目录路径")
    parser.add_argument("--runs-root", help="可选覆盖运行记录根目录（默认 ~/baton-runs）")

    args = parser.parse_args(argv)
    repo_root = pathlib.Path(args.repo_root).resolve() if args.repo_root else _resolve_main_repo_root()
    runs_root = pathlib.Path(args.runs_root).expanduser().resolve() if args.runs_root else (pathlib.Path.home() / "baton-runs")
    cfg = PipelineConfig(repo_root=repo_root, runs_root=runs_root)

    try:
        if args.reason is not None and not args.abandon:
            raise PipelineHaltError(7, "REASON_WITHOUT_ABANDON", "--reason 只能与 --abandon 配合使用")
        grant_dec = None
        if args.grant_plan_round is not None:
            if not args.resume:
                raise PipelineHaltError(7, "GRANT_WITHOUT_RESUME", "--grant-plan-round 只能与 --resume 配合使用")
            grant_dec = args.grant_plan_round.strip()
            if not re.fullmatch(r"DEC-[0-9]{8}-[0-9]{2}", grant_dec):
                raise PipelineHaltError(7, "GRANT_PLAN_ROUND_BAD_ID", f"--grant-plan-round 的决定编号格式应为 DEC-YYYYMMDD-NN，实际 {grant_dec!r}")
        if args.accept_rebuilt_branch and not args.resume:
            raise PipelineHaltError(
                7,
                "ACCEPT_REBUILT_BRANCH_WITHOUT_RESUME",
                "--accept-rebuilt-branch 只能与 --resume 配合使用",
            )
        if args.status:
            return run_status(cfg)
        if args.selftest:
            return run_selftest(cfg)

        engine = PipelineEngine(cfg)
        if args.abandon:
            if args.reason is None or not args.reason.strip():
                raise PipelineHaltError(7, "ABANDON_REASON_REQUIRED", "--abandon 必须提供非空的 --reason \"<原因>\"")
            return engine.abandon(args.abandon.strip(), args.reason)
        if args.dry_run_step:
            return engine.start_new(mode="dry-run-step", target_step_id=args.dry_run_step.strip())
        if args.step:
            return engine.start_new(mode="step", target_step_id=args.step.strip())
        if args.run:
            return engine.start_new(mode="run")
        if args.resume:
            return engine.resume(
                args.resume.strip(),
                grant_dec=grant_dec,
                accept_rebuilt_branch=bool(args.accept_rebuilt_branch),
            )
        return EXIT_CODE_OK
    except PipelineHaltError as err:
        print(str(err), file=sys.stderr)
        return err.exit_code


if __name__ == "__main__":
    sys.exit(main())
