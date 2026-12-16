#!/usr/bin/env python3
"""单实例运行锁（当次 ps 核验与残留锁接管）、state.json 原子持久化与白名单校验、NON_BLOCKING 观察汇总及桌面通知。"""

from __future__ import annotations

import datetime
import json
import os
import pathlib
import subprocess
from typing import Any, Callable, Dict, List, Optional

from .config import (
    VALID_HALT_CATEGORIES,
    VALID_PHASES,
    VALID_RUN_MODES,
    VALID_RUN_STATUSES,
    PipelineHaltError,
    build_subprocess_env,
)

REQUIRED_STATE_KEYS = frozenset({
    "schema_version",
    "run_id",
    "mode",
    "status",
    "step_id",
    "phase",
    "plan_fix_round",
    "impl_fix_round",
    "subgoal_index",
    "subgoal_total",
    "req_code",
    "base_main_sha",
    "prev_branch_anchor_sha",
    "suite_sha",
    "verified_sha",
    "pre_restart_pid",
    "declared_db_delta",
    "completed_steps",
    "halt_category",
    "halt_code",
    "halt_reason",
    "updated_at",
})


def atomic_write_json(target_path: pathlib.Path, payload: Dict[str, Any]) -> None:
    """写 .tmp + flush + fsync + os.replace 原子落盘。"""
    target_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = target_path.parent / f".{target_path.name}.{os.getpid()}.tmp"
    content = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    with open(tmp_path, "w", encoding="utf-8") as f:
        f.write(content)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp_path, target_path)


def validate_state_dict(state: Any) -> Dict[str, Any]:
    """R17：按严格白名单校验 state.json，出现未知键、缺键或未知阶段/状态一律判停。"""
    if not isinstance(state, dict):
        raise PipelineHaltError(7, "STATE_NOT_OBJECT", "state.json 顶层必须是 JSON 对象")
    missing = REQUIRED_STATE_KEYS - set(state.keys())
    if missing:
        raise PipelineHaltError(7, "STATE_KEYS_MISSING", f"state.json 缺少必填键: {sorted(missing)}")
    extra = set(state.keys()) - REQUIRED_STATE_KEYS
    if extra:
        raise PipelineHaltError(7, "STATE_UNKNOWN_KEYS", f"state.json 含有未知键（白名单拒绝）: {sorted(extra)}")
    if state.get("schema_version") != 1:
        raise PipelineHaltError(7, "STATE_SCHEMA_VERSION_INVALID", f"不支持的 state schema_version: {state.get('schema_version')!r}")
    if state.get("mode") not in VALID_RUN_MODES:
        raise PipelineHaltError(7, "STATE_UNKNOWN_MODE", f"state.json 出现未知 mode: {state.get('mode')!r}")
    if state.get("status") not in VALID_RUN_STATUSES:
        raise PipelineHaltError(7, "STATE_UNKNOWN_STATUS", f"state.json 出现未知 status: {state.get('status')!r}")
    if state.get("phase") not in VALID_PHASES:
        raise PipelineHaltError(7, "STATE_UNKNOWN_PHASE", f"state.json 出现未知 phase（白名单拒绝）: {state.get('phase')!r}")
    halt_cat = state.get("halt_category")
    if halt_cat is not None and halt_cat not in VALID_HALT_CATEGORIES:
        raise PipelineHaltError(7, "STATE_UNKNOWN_HALT_CATEGORY", f"state.json 出现未知 halt_category: {halt_cat!r}")
    for int_k in ("plan_fix_round", "impl_fix_round", "subgoal_index", "subgoal_total"):
        val = state.get(int_k)
        if not isinstance(val, int) or isinstance(val, bool) or val < 0:
            raise PipelineHaltError(7, "STATE_INT_FIELD_INVALID", f"state.json 字段 {int_k} 非法: {val!r}")
    pre_pid = state.get("pre_restart_pid")
    if pre_pid is not None and (not isinstance(pre_pid, int) or isinstance(pre_pid, bool) or pre_pid <= 0):
        raise PipelineHaltError(7, "STATE_PRE_RESTART_PID_INVALID", f"state.json 字段 pre_restart_pid 非法: {pre_pid!r}")
    if not isinstance(state.get("completed_steps"), list):
        raise PipelineHaltError(7, "STATE_COMPLETED_STEPS_INVALID", "state.json completed_steps 必须是数组")
    return state


def save_validated_state(state_path: pathlib.Path, state: Dict[str, Any]) -> None:
    state["updated_at"] = datetime.datetime.now().isoformat(timespec="seconds")
    validate_state_dict(state)
    atomic_write_json(state_path, state)


def load_validated_state(state_path: pathlib.Path) -> Dict[str, Any]:
    if not state_path.is_file():
        raise PipelineHaltError(7, "STATE_FILE_MISSING", f"找不到断点状态文件: {state_path}")
    try:
        raw = json.loads(state_path.read_text(encoding="utf-8"))
    except Exception as exc:
        raise PipelineHaltError(7, "STATE_JSON_INVALID", f"state.json 解析失败: {exc}") from exc
    return validate_state_dict(raw)


def is_pid_alive_via_ps(pid: int) -> bool:
    """R11、第十一节：一律通过当次 ps 输出判断进程是否存在。"""
    if not isinstance(pid, int) or pid <= 0:
        return False
    res = subprocess.run(
        ["ps", "-p", str(pid), "-o", "pid="],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if res.returncode != 0:
        return False
    for tok in res.stdout.strip().splitlines():
        if tok.strip() == str(pid):
            return True
    return False


class PipelineLock:
    """R11：单实例运行锁；持有进程仍存活则拒绝启动，持有进程已不存在则记录后接管。"""

    def __init__(
        self,
        runs_root: pathlib.Path,
        run_id: str,
        pid_alive_fn: Callable[[int], bool] = is_pid_alive_via_ps,
    ):
        self.runs_root = runs_root
        self.lock_path = runs_root / ".pipeline.lock"
        self.run_id = run_id
        self.pid_alive_fn = pid_alive_fn
        self.acquired = False
        self.taken_over_stale_pid: Optional[int] = None

    def acquire(self) -> Optional[int]:
        self.runs_root.mkdir(parents=True, exist_ok=True)
        my_pid = os.getpid()
        if self.lock_path.exists():
            try:
                existing = json.loads(self.lock_path.read_text(encoding="utf-8"))
            except Exception as exc:
                raise PipelineHaltError(
                    7,
                    "LOCK_FILE_CORRUPTED",
                    f"运行锁文件 {self.lock_path} 损坏无法解析，拒绝盲目接管: {exc}",
                ) from exc
            if not isinstance(existing, dict) or not isinstance(existing.get("pid"), int):
                raise PipelineHaltError(7, "LOCK_FILE_INVALID", f"运行锁文件 {self.lock_path} 结构非法")
            holder_pid = existing["pid"]
            if holder_pid != my_pid and self.pid_alive_fn(holder_pid):
                raise PipelineHaltError(
                    7,
                    "PIPELINE_ALREADY_RUNNING",
                    f"检测到另一个自动推进实例正在运行 (PID={holder_pid}, run_id={existing.get('run_id')!r})，拒绝并发启动",
                )
            if holder_pid != my_pid:
                self.taken_over_stale_pid = holder_pid

        payload = {
            "pid": my_pid,
            "run_id": self.run_id,
            "started_at": datetime.datetime.now().isoformat(timespec="seconds"),
            "taken_over_stale_pid": self.taken_over_stale_pid,
        }
        atomic_write_json(self.lock_path, payload)
        self.acquired = True
        return self.taken_over_stale_pid

    def release(self) -> None:
        if not self.acquired:
            return
        self.acquired = False
        if not self.lock_path.exists():
            return
        try:
            existing = json.loads(self.lock_path.read_text(encoding="utf-8"))
            if isinstance(existing, dict) and existing.get("pid") == os.getpid():
                self.lock_path.unlink()
        except Exception:
            pass

    def __enter__(self) -> "PipelineLock":
        self.acquire()
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.release()


def append_non_blocking_observations(
    run_dir: pathlib.Path,
    *,
    step_id: str,
    phase: str,
    round_num: int,
    findings: List[Dict[str, Any]],
) -> int:
    """R12：把审查结论中的 NON_BLOCKING 观察汇总到 <run_dir>/observations.md，供里程碑复盘使用。"""
    non_blocking = [f for f in findings if isinstance(f, dict) and f.get("severity") == "NON_BLOCKING"]
    if not non_blocking:
        return 0
    obs_path = run_dir / "observations.md"
    is_new = not obs_path.exists()
    ts = datetime.datetime.now().isoformat(timespec="seconds")
    lines: List[str] = []
    if is_new:
        lines.append("# 自动推进非阻塞观察汇总（`NON_BLOCKING`）\n")
        lines.append("本文件由调度脚本自动汇总各轮审查中的 `NON_BLOCKING` 观察项，供阶段里程碑复盘审阅。\n")
    lines.append(f"\n## 步骤 `{step_id}` · `{phase}`（第 `{round_num}` 轮，`{ts}`）\n")
    for idx, item in enumerate(non_blocking, 1):
        loc = item.get("location") or "—"
        title = item.get("title") or item.get("summary") or "观察项"
        detail = item.get("detail") or ""
        lines.append(f"{idx}. **{title}**（位置：`{loc}`）：{detail}")
    with open(obs_path, "a", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    return len(non_blocking)


def send_macos_notification(
    message: str,
    *,
    title: str = "Baton 自动推进已停下",
    subtitle: str = "",
    enabled: bool = True,
) -> bool:
    """通过 osascript argv 安全发送本机桌面通知（避免引号注入）。"""
    if not enabled:
        return False
    script_args = [
        "osascript",
        "-e",
        "on run argv",
        "-e",
        'display notification (item 1 of argv) with title (item 2 of argv) subtitle (item 3 of argv) sound name "Glass"',
        "-e",
        "end run",
        "--",
        message[:240],
        title[:80],
        subtitle[:80],
    ]
    res = subprocess.run(
        script_args,
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    return res.returncode == 0


def write_halted_markdown(run_dir: pathlib.Path, state: Dict[str, Any], err: PipelineHaltError) -> pathlib.Path:
    halted_path = run_dir / "HALTED.md"
    ts = datetime.datetime.now().isoformat(timespec="seconds")
    text = (
        f"# Baton 自动推进停机记录\n\n"
        f"- **时间**：`{ts}`\n"
        f"- **运行目录**：`{run_dir}`\n"
        f"- **当前步骤**：`{state.get('step_id')}`\n"
        f"- **当前阶段**：`{state.get('phase')}`\n"
        f"- **停下类别**：第 `{err.category}` 类（错误码 `{err.code}`，退出码 `{err.exit_code}`）\n"
        f"- **原因说明**：{err.detail}\n"
        f"- **锚点信息**：`base_main_sha={state.get('base_main_sha')}`, "
        f"`prev_branch_anchor_sha={state.get('prev_branch_anchor_sha')}`, "
        f"`suite_sha={state.get('suite_sha')}`, `verified_sha={state.get('verified_sha')}`\n\n"
        f"## 恢复方式\n\n"
        f"1. 先查看状态：`python3 scripts/auto-pipeline.py --status`\n"
        f"2. 排障或完成门禁决策合入后从断点续跑：`caffeinate -i python3 scripts/auto-pipeline.py --resume latest`\n"
    )
    halted_path.write_text(text, encoding="utf-8")
    return halted_path
