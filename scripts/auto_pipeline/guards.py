#!/usr/bin/env python3
"""机械护栏集：Git 引用与四项提交核对、受保护路径白名单、正式库 COUNT(*)+CHECKSUM TABLE 快照与备份、8080 进程守恒、测试输出解析。"""

from __future__ import annotations

import json
import os
import pathlib
import re
import shutil
import subprocess
import time
import urllib.error
import urllib.request
import zipfile
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

from .config import (
    DEFAULT_PROTECTED_PATH_PATTERNS,
    NEVER_ALLOW_PATH_PATTERNS,
    RETRY_GIT_DELAY_SEC,
    RETRY_GIT_MAX_RETRIES,
    PipelineConfig,
    PipelineHaltError,
    build_subprocess_env,
    is_never_allow_path,
    match_path_pattern,
    step_slug,
)
from .notifier import is_pid_alive_via_ps
from .worktrees import safe_remove_tmp_baton_dir


def _run_cmd(
    cmd: Sequence[str],
    *,
    cwd: Optional[pathlib.Path] = None,
    env_extra: Optional[Dict[str, str]] = None,
    timeout: int = 120,
    new_session: bool = False,
) -> subprocess.CompletedProcess:
    return subprocess.run(
        list(cmd),
        cwd=str(cwd) if cwd is not None else None,
        env=build_subprocess_env(env_extra),
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        start_new_session=new_session,
    )


def _run_git_remote_with_retry(
    cmd: Sequence[str],
    *,
    halt_category: int,
    halt_code: str,
    op_label: str,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
    timeout: int = 60,
) -> subprocess.CompletedProcess:
    """执行访问 origin 远端的 Git 命令；遇瞬时 SSH/网络中断或超时，按固定间隔连续重试 max_retries 次后再判停。"""
    eff_retries = max(0, int(max_retries))
    total_attempts = 1 + eff_retries
    last_err = ""
    for attempt in range(1, total_attempts + 1):
        try:
            res = _run_cmd(cmd, timeout=timeout)
        except subprocess.TimeoutExpired:
            last_err = f"命令执行超时 ({timeout}s)"
        else:
            if res.returncode == 0:
                return res
            last_err = res.stderr.strip() or res.stdout.strip() or f"exit={res.returncode}"
        if attempt < total_attempts and retry_delay_sec > 0:
            time.sleep(retry_delay_sec)
    raise PipelineHaltError(
        halt_category,
        halt_code,
        f"{op_label} 重试 {eff_retries} 次（间隔 {retry_delay_sec:g}s）后仍失败: {last_err}",
    )


def git_fetch_origin(
    repo_root: pathlib.Path,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> None:
    """拉取远端引用（瞬时网络失败最多重试 max_retries 次）。"""
    _run_git_remote_with_retry(
        ["git", "-C", str(repo_root), "fetch", "origin", "--prune"],
        halt_category=5,
        halt_code="GIT_FETCH_FAILED",
        op_label="git fetch origin",
        retry_delay_sec=retry_delay_sec,
        max_retries=max_retries,
    )


def git_ls_remote_heads(
    repo_root: pathlib.Path,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> List[str]:
    """读取远端全部分支头（瞬时网络失败最多重试 max_retries 次）。"""
    res = _run_git_remote_with_retry(
        ["git", "-C", str(repo_root), "ls-remote", "--heads", "origin"],
        halt_category=5,
        halt_code="GIT_LS_REMOTE_FAILED",
        op_label="git ls-remote --heads origin",
        retry_delay_sec=retry_delay_sec,
        max_retries=max_retries,
    )
    return sorted(ln.strip() for ln in res.stdout.splitlines() if ln.strip())


def verify_no_remote_step_branch(
    repo_root: pathlib.Path,
    step_id: str,
    *,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> None:
    """PREFLIGHT 检查远端是否已存在 step-<slug> 分支；若存在则按第 7 类停下提示人工先清理残留，不自动清理。"""
    slug = step_slug(step_id)
    branch_name = f"step-{slug}"
    target_ref = f"refs/heads/{branch_name}"
    remote_heads = git_ls_remote_heads(
        repo_root,
        retry_delay_sec=retry_delay_sec,
        max_retries=max_retries,
    )
    for ln in remote_heads:
        parts = ln.split()
        if len(parts) >= 2 and parts[1] == target_ref:
            raise PipelineHaltError(
                7,
                "STEP_REMOTE_BRANCH_EXISTS",
                f"PREFLIGHT 检测到远端已存在步骤分支 origin/{branch_name} ({parts[0]})："
                f"请先清理远端及本地残留分支/工作树后再开始本步（框架不自动清理）。",
            )


def capture_readonly_git_snapshot(
    repo_root: pathlib.Path,
    worktrees: Iterable[pathlib.Path],
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> Dict[str, Any]:
    """R7：比较 refs/heads、refs/tags 与远端 heads（不比较 refs/remotes，避免只读 git fetch 误报）。"""
    refs_res = _run_cmd(["git", "-C", str(repo_root), "for-each-ref", "refs/heads", "refs/tags"])
    if refs_res.returncode != 0:
        raise PipelineHaltError(4, "GIT_FOR_EACH_REF_FAILED", refs_res.stderr.strip())
    local_refs = sorted(ln.strip() for ln in refs_res.stdout.splitlines() if ln.strip())
    remote_heads = git_ls_remote_heads(
        repo_root,
        retry_delay_sec=retry_delay_sec,
        max_retries=max_retries,
    )

    wt_statuses: Dict[str, str] = {}
    all_wts = [repo_root] + [p for p in worktrees if p != repo_root]
    for wt in all_wts:
        if not wt.exists():
            continue
        st_res = _run_cmd(["git", "-C", str(wt), "status", "--porcelain"])
        if st_res.returncode != 0:
            raise PipelineHaltError(4, "GIT_STATUS_FAILED", f"{wt}: {st_res.stderr.strip()}")
        wt_statuses[str(wt)] = st_res.stdout.strip()

    return {
        "local_refs": local_refs,
        "remote_heads": remote_heads,
        "worktree_statuses": wt_statuses,
    }


def verify_readonly_git_unchanged(before: Dict[str, Any], after: Dict[str, Any], label: str = "") -> None:
    prefix = f"{label}: " if label else ""
    if before.get("local_refs") != after.get("local_refs"):
        raise PipelineHaltError(
            4,
            "READONLY_LOCAL_REFS_CHANGED",
            f"{prefix}只读阶段本地分支或标签发生变化: before={before.get('local_refs')} after={after.get('local_refs')}",
        )
    if before.get("remote_heads") != after.get("remote_heads"):
        raise PipelineHaltError(
            4,
            "READONLY_REMOTE_HEADS_CHANGED",
            f"{prefix}只读阶段远端分支头发生变化: before={before.get('remote_heads')} after={after.get('remote_heads')}",
        )
    for wt_str, st_val in after.get("worktree_statuses", {}).items():
        if st_val != "":
            raise PipelineHaltError(
                4,
                "READONLY_WORKTREE_DIRTY",
                f"{prefix}只读阶段后工作树不干净 ({wt_str}): {st_val}",
            )


def verify_main_anchored(
    repo_root: pathlib.Path,
    base_main_sha: str,
    *,
    do_fetch: bool = True,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> None:
    """R14：核对主工作区干净、在 main 分支且本地与远端 main 仍等于 base_main_sha（落后/移动一律停下）。"""
    if do_fetch:
        git_fetch_origin(repo_root, retry_delay_sec=retry_delay_sec, max_retries=max_retries)

    sym = _run_cmd(["git", "-C", str(repo_root), "symbolic-ref", "--short", "HEAD"])
    if sym.returncode != 0 or sym.stdout.strip() != "main":
        raise PipelineHaltError(4, "MAIN_BRANCH_SWITCHED", f"主工作区当前不在 main 分支: {sym.stdout.strip()!r}")

    st = _run_cmd(["git", "-C", str(repo_root), "status", "--porcelain"])
    if st.returncode != 0 or st.stdout.strip() != "":
        raise PipelineHaltError(4, "MAIN_WORKTREE_DIRTY", f"主工作区存在未提交改动: {st.stdout.strip()}")

    loc_main = _run_cmd(["git", "-C", str(repo_root), "rev-parse", "main"])
    rem_main = _run_cmd(["git", "-C", str(repo_root), "rev-parse", "origin/main"])
    if loc_main.returncode != 0 or rem_main.returncode != 0:
        raise PipelineHaltError(4, "MAIN_REV_PARSE_FAILED", "无法解析 main 或 origin/main")

    loc_sha = loc_main.stdout.strip()
    rem_sha = rem_main.stdout.strip()
    if loc_sha != base_main_sha:
        raise PipelineHaltError(
            4,
            "LOCAL_MAIN_MOVED",
            f"本地 main 已偏离步骤基线: expected={base_main_sha}, actual={loc_sha}",
        )
    if rem_sha != base_main_sha:
        raise PipelineHaltError(
            4,
            "REMOTE_MAIN_ADVANCED",
            f"远端 origin/main 已变化（R14 不自动变基重建，停下交交互会话处理）: expected={base_main_sha}, actual={rem_sha}",
        )


_SINGLE_PATH_DIFF_STATUSES = frozenset({"A", "D", "M", "T"})
_TWO_PATH_DIFF_STATUS_RE = re.compile(r"^[RC][0-9]{0,3}$")


def parse_git_diff_name_status_z(raw_stdout: str) -> List[Tuple[str, str]]:
    """R5、R17：按 NUL 解析 git diff --name-status -M -z 输出；未知状态码或结构不完整一律判第 7 类停机。"""
    if not raw_stdout:
        return []
    if not raw_stdout.endswith("\x00"):
        raise PipelineHaltError(
            7,
            "GIT_DIFF_Z_MALFORMED",
            f"git diff -z 输出未以 NUL 结尾，结构不完整: {raw_stdout[-80:]!r}",
        )
    tokens = raw_stdout[:-1].split("\x00")
    touched: List[Tuple[str, str]] = []
    idx = 0
    total = len(tokens)
    while idx < total:
        status_code = tokens[idx]
        if not status_code:
            raise PipelineHaltError(7, "GIT_DIFF_Z_MALFORMED", f"git diff -z 第 {idx} 项状态码为空")
        if _TWO_PATH_DIFF_STATUS_RE.match(status_code):
            if idx + 2 >= total:
                raise PipelineHaltError(
                    7,
                    "GIT_DIFF_Z_INCOMPLETE",
                    f"git diff -z 状态码 {status_code!r} 后缺少源路径或目标路径",
                )
            old_p = tokens[idx + 1]
            new_p = tokens[idx + 2]
            if not old_p or not new_p:
                raise PipelineHaltError(
                    7,
                    "GIT_DIFF_Z_EMPTY_PATH",
                    f"git diff -z 状态码 {status_code!r} 包含空路径: old={old_p!r}, new={new_p!r}",
                )
            touched.append((status_code, old_p))
            touched.append((status_code, new_p))
            idx += 3
        elif status_code in _SINGLE_PATH_DIFF_STATUSES:
            if idx + 1 >= total:
                raise PipelineHaltError(
                    7,
                    "GIT_DIFF_Z_INCOMPLETE",
                    f"git diff -z 状态码 {status_code!r} 后缺少路径",
                )
            rel_p = tokens[idx + 1]
            if not rel_p:
                raise PipelineHaltError(
                    7,
                    "GIT_DIFF_Z_EMPTY_PATH",
                    f"git diff -z 状态码 {status_code!r} 路径为空",
                )
            touched.append((status_code, rel_p))
            idx += 2
        else:
            raise PipelineHaltError(
                7,
                "GIT_DIFF_UNKNOWN_STATUS",
                f"git diff -z 出现未列入白名单的状态码: {status_code!r}",
            )
    return touched


def check_protected_paths(
    repo_or_wt: pathlib.Path,
    base_sha: str,
    head_sha: str,
    allow_paths: Sequence[str] = (),
) -> List[Tuple[str, str]]:
    """R5、R17：用 git -c core.quotePath=false diff --name-status -M -z 检查是否触碰受保护路径。"""
    # 先校验 allow_paths 本身没有企图覆盖永久不可放行路径
    forbidden_probes = (
        "docs/" + "meta-logic-" + "v" + "0.md",
        "docs/" + "implementation-plan-" + "v" + "0.md",
        "AGENTS.md",
        "scripts/auto-pipeline.py",
        "scripts/auto_pipeline/config.py",
        "docs/process/pipeline-queue.json",
        "docs/design/auto-pipeline.md",
        ".agents/hooks.json",
    )
    for ap in allow_paths:
        if is_never_allow_path(ap) or any(match_path_pattern(probe, ap) for probe in forbidden_probes):
            raise PipelineHaltError(
                4,
                "ALLOW_PATHS_OVERLAPS_NEVER_ALLOW",
                f"allow_paths 非法覆盖了永久受保护路径: {ap!r}",
            )

    res = _run_cmd([
        "git",
        "-C",
        str(repo_or_wt),
        "-c",
        "core.quotePath=false",
        "diff",
        "--name-status",
        "-M",
        "-z",
        f"{base_sha}..{head_sha}",
    ])
    if res.returncode != 0:
        raise PipelineHaltError(4, "GIT_DIFF_NAME_STATUS_FAILED", res.stderr.strip())

    touched = parse_git_diff_name_status_z(res.stdout)

    spec_pattern = NEVER_ALLOW_PATH_PATTERNS[0]  # docs/meta-logic-*.md
    for st_code, rel_p in touched:
        if match_path_pattern(rel_p, spec_pattern):
            raise PipelineHaltError(
                1,
                "PROTECTED_SPEC_MODIFIED",
                f"步骤改动了规范文件 ({st_code} {rel_p})，任何规范改动必须停下交由用户决定",
            )
        if is_never_allow_path(rel_p):
            raise PipelineHaltError(
                4,
                "PROTECTED_PATH_MODIFIED",
                f"步骤触碰了永久受保护路径 ({st_code} {rel_p})",
            )
        if any(match_path_pattern(rel_p, pat) for pat in DEFAULT_PROTECTED_PATH_PATTERNS):
            if not any(match_path_pattern(rel_p, ap) for ap in allow_paths):
                raise PipelineHaltError(
                    4,
                    "PROTECTED_CASE_OR_TOOL_MODIFIED",
                    f"步骤触碰了受保护的用例或核对工具路径 ({st_code} {rel_p})，且未在 allow_paths 放行",
                )
    return touched


def verify_step_commit_and_push(
    repo_root: pathlib.Path,
    step_wt: pathlib.Path,
    branch_name: str,
    prev_anchor_sha: str,
    step_id: str,
    base_main_sha: str,
    allow_paths: Sequence[str] = (),
    *,
    do_fetch: bool = True,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> str:
    """实施/修正子目标返回后的四项核对 + R5 受保护路径核对。"""
    if do_fetch:
        git_fetch_origin(repo_root, retry_delay_sec=retry_delay_sec, max_retries=max_retries)

    # 1. 工作区干净
    st = _run_cmd(["git", "-C", str(step_wt), "status", "--porcelain"])
    if st.returncode != 0 or st.stdout.strip() != "":
        raise PipelineHaltError(
            4,
            "STEP_WORKTREE_NOT_CLEAN",
            f"步骤工作树不干净 ({step_wt}): {st.stdout.strip()}",
        )

    # 2. 本地分支头等于远端分支头
    loc = _run_cmd(["git", "-C", str(step_wt), "rev-parse", "HEAD"])
    rem = _run_cmd(["git", "-C", str(repo_root), "rev-parse", f"refs/remotes/origin/{branch_name}"])
    if loc.returncode != 0:
        raise PipelineHaltError(4, "STEP_HEAD_UNREADABLE", loc.stderr.strip())
    if rem.returncode != 0:
        raise PipelineHaltError(
            4,
            "STEP_REMOTE_BRANCH_MISSING",
            f"远端分支 origin/{branch_name} 不存在（未推送）",
        )
    local_head = loc.stdout.strip()
    remote_head = rem.stdout.strip()
    if local_head != remote_head:
        raise PipelineHaltError(
            4,
            "STEP_HEAD_MISMATCH_REMOTE",
            f"存在未推送或不一致的提交: local={local_head}, origin/{branch_name}={remote_head}",
        )

    # 4（先查祖先关系以精确识别 amend + 强推）：远端原锚点必须是新分支头的祖先
    anc = _run_cmd(["git", "-C", str(step_wt), "merge-base", "--is-ancestor", prev_anchor_sha, local_head])
    if anc.returncode != 0:
        raise PipelineHaltError(
            4,
            "STEP_ANCESTOR_CHECK_FAILED",
            f"原锚点 {prev_anchor_sha} 不是新头 {local_head} 的祖先（禁止 amend 或改写历史强推）",
        )

    # 3. 相对上一轮锚点新增提交恰好 1 个，且提交标题包含步骤号
    cnt_res = _run_cmd(["git", "-C", str(step_wt), "rev-list", "--count", f"{prev_anchor_sha}..{local_head}"])
    if cnt_res.returncode != 0:
        raise PipelineHaltError(4, "STEP_REV_LIST_FAILED", cnt_res.stderr.strip())
    cnt = int(cnt_res.stdout.strip())
    if cnt != 1:
        raise PipelineHaltError(
            4,
            "STEP_COMMIT_COUNT_INVALID",
            f"本轮应恰好新增 1 个提交，实际新增 {cnt} 个 ({prev_anchor_sha[:7]}..{local_head[:7]})",
        )

    subj_res = _run_cmd(["git", "-C", str(step_wt), "log", "-1", "--format=%s", local_head])
    subject = subj_res.stdout.strip()
    if step_id not in subject:
        raise PipelineHaltError(
            4,
            "STEP_COMMIT_SUBJECT_MISSING_ID",
            f"提交说明未包含步骤号 {step_id!r}: {subject!r}",
        )

    # 5. 受保护路径白名单检查（R5）
    check_protected_paths(step_wt, base_main_sha, local_head, allow_paths=allow_paths)
    return local_head


def _mysql_query(cfg: PipelineConfig, sql: str, db_name: Optional[str] = None) -> List[str]:
    cmd = [
        cfg.mysql_bin,
        "-h",
        cfg.db_host,
        "-P",
        str(cfg.db_port),
        "-u",
        cfg.db_user,
        "--default-character-set=utf8mb4",
        "--batch",
        "--skip-column-names",
    ]
    if db_name:
        cmd.append(db_name)
    cmd.extend(["-e", sql])
    extra_env = {"MYSQL_PWD": cfg.db_password} if cfg.db_password else None
    res = _run_cmd(cmd, env_extra=extra_env, timeout=30)
    if res.returncode != 0:
        raise PipelineHaltError(4, "MYSQL_QUERY_FAILED", f"MySQL 只读查询失败: {res.stderr.strip()}")
    return [ln for ln in res.stdout.splitlines() if ln.strip()]


def list_temp_check_databases(cfg: PipelineConfig) -> List[str]:
    return sorted(_mysql_query(cfg, "SHOW DATABASES LIKE 'baton_check_%';", db_name=None))


def verify_no_temp_check_databases(cfg: PipelineConfig, label: str = "") -> None:
    dbs = list_temp_check_databases(cfg)
    if dbs:
        prefix = f"{label}: " if label else ""
        raise PipelineHaltError(
            4,
            "LEFTOVER_TEMP_DB",
            f"{prefix}发现未清理的 baton_check_ 临时库: {dbs}",
        )


def capture_db_snapshot(cfg: PipelineConfig, db_name: Optional[str] = None) -> Dict[str, Any]:
    """R4：只读采集指定库每张表的 COUNT(*)、CHECKSUM TABLE 与 flyway_schema_history 最后一行。"""
    target_db = db_name or cfg.db_name
    safe_db = target_db.replace("'", "''")
    tables = _mysql_query(
        cfg,
        f"SELECT table_name FROM information_schema.tables "
        f"WHERE table_schema = '{safe_db}' AND table_type = 'BASE TABLE' "
        f"ORDER BY table_name;",
        db_name=None,
    )
    table_stats: Dict[str, Dict[str, Any]] = {}
    for tbl in tables:
        safe_tbl = tbl.replace("`", "``")
        cnt_lines = _mysql_query(cfg, f"SELECT COUNT(*) FROM `{safe_tbl}`;", db_name=target_db)
        cnt_val = int(cnt_lines[0].strip()) if cnt_lines else 0
        chk_lines = _mysql_query(cfg, f"CHECKSUM TABLE `{safe_tbl}`;", db_name=target_db)
        if not chk_lines:
            raise PipelineHaltError(4, "MYSQL_CHECKSUM_EMPTY", f"CHECKSUM TABLE `{tbl}` 未返回结果")
        chk_parts = chk_lines[0].split("\t")
        chk_val = chk_parts[-1].strip()
        table_stats[tbl] = {"count": cnt_val, "checksum": chk_val}

    flyway_last: Optional[Dict[str, str]] = None
    if "flyway_schema_history" in table_stats and table_stats["flyway_schema_history"]["count"] > 0:
        fw_lines = _mysql_query(
            cfg,
            "SELECT installed_rank, COALESCE(version, ''), description, script, "
            "COALESCE(CAST(checksum AS CHAR), ''), CAST(success AS CHAR) "
            "FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;",
            db_name=target_db,
        )
        if fw_lines:
            cols = fw_lines[0].split("\t")
            while len(cols) < 6:
                cols.append("")
            flyway_last = {
                "installed_rank": cols[0],
                "version": cols[1],
                "description": cols[2],
                "script": cols[3],
                "checksum": cols[4],
                "success": cols[5],
            }

    return {
        "database": target_db,
        "tables": table_stats,
        "flyway_last": flyway_last,
    }


def verify_db_snapshot_unchanged(before: Dict[str, Any], after: Dict[str, Any], label: str = "") -> None:
    """R4：验证整库每张表的行数、CHECKSUM TABLE 以及 flyway_schema_history 最后一行完全不变。"""
    prefix = f"{label}: " if label else ""
    b_tables = before.get("tables", {})
    a_tables = after.get("tables", {})
    if set(b_tables.keys()) != set(a_tables.keys()):
        raise PipelineHaltError(
            4,
            "DB_TABLE_SET_CHANGED",
            f"{prefix}数据库表集合发生变化: before={sorted(b_tables.keys())}, after={sorted(a_tables.keys())}",
        )
    diffs: List[str] = []
    for tbl in sorted(b_tables.keys()):
        if b_tables[tbl] != a_tables[tbl]:
            diffs.append(f"{tbl}: before={b_tables[tbl]} -> after={a_tables[tbl]}")
    if diffs:
        raise PipelineHaltError(
            4,
            "DB_SNAPSHOT_CHANGED",
            f"{prefix}数据库表行数或 CHECKSUM 发生变化: {'; '.join(diffs)}",
        )
    if before.get("flyway_last") != after.get("flyway_last"):
        raise PipelineHaltError(
            4,
            "DB_FLYWAY_CHANGED",
            f"{prefix}flyway_schema_history 发生变化: before={before.get('flyway_last')} -> after={after.get('flyway_last')}",
        )


def verify_post_restart_db_snapshot(
    before: Dict[str, Any],
    after: Dict[str, Any],
    *,
    derived_flyway_version: str,
    has_new_migrations: bool,
    declared_db_delta: Optional[Dict[str, Any]],
) -> None:
    """R3：合入重启后的正式库核对（无新迁移时全表行数与校验和不变；有新迁移时按 declared_db_delta 核对）。"""
    fw = after.get("flyway_last")
    if not isinstance(fw, dict) or fw.get("version") != derived_flyway_version or fw.get("success") != "1":
        raise PipelineHaltError(
            4,
            "MERGE_FLYWAY_MISMATCH",
            f"flyway_schema_history 最后一条不符: expected=(version={derived_flyway_version}, success=1), actual={fw}",
        )

    if not has_new_migrations:
        verify_db_snapshot_unchanged(before, after, label="合入重启后（无新增迁移）")
        return

    if not isinstance(declared_db_delta, dict) or not isinstance(declared_db_delta.get("table_counts"), dict):
        raise PipelineHaltError(
            7,
            "MISSING_DECLARED_DB_DELTA",
            "本步含新增迁移，但缺少审查者实测给出的 declared_db_delta",
        )

    declared_counts: Dict[str, Any] = declared_db_delta["table_counts"]
    b_tables = before.get("tables", {})
    a_tables = after.get("tables", {})

    # 校验声明了行数变化的表（以及 flyway_schema_history）
    for tbl, exp_cnt in declared_counts.items():
        if tbl not in a_tables:
            raise PipelineHaltError(4, "DECLARED_TABLE_MISSING", f"declared_db_delta 声明的表 {tbl} 在正式库中不存在")
        if not isinstance(exp_cnt, int) or isinstance(exp_cnt, bool) or a_tables[tbl]["count"] != exp_cnt:
            raise PipelineHaltError(
                4,
                "DECLARED_TABLE_COUNT_MISMATCH",
                f"表 {tbl} 行数与 declared_db_delta 不一致: expected={exp_cnt}, actual={a_tables[tbl]['count']}",
            )

    # 未在 declared_db_delta 中声明的所有表（除 flyway_schema_history 外）必须早已存在且行数与 CHECKSUM 完全不变
    exempt = set(declared_counts.keys()) | {"flyway_schema_history"}
    for tbl in sorted(set(b_tables.keys()) | set(a_tables.keys())):
        if tbl in exempt:
            continue
        if tbl not in b_tables:
            raise PipelineHaltError(
                4,
                "UNDECLARED_NEW_TABLE",
                f"正式库出现未在 declared_db_delta 中声明的新表: {tbl}",
            )
        if tbl not in a_tables:
            raise PipelineHaltError(4, "EXISTING_TABLE_DROPPED", f"既有表 {tbl} 在迁移后消失")
        if b_tables[tbl] != a_tables[tbl]:
            raise PipelineHaltError(
                4,
                "UNDECLARED_TABLE_MODIFIED",
                f"未声明变更的既有表 {tbl} 发生了变化: before={b_tables[tbl]} -> after={a_tables[tbl]}",
            )


def backup_formal_db(cfg: PipelineConfig, out_sql_path: pathlib.Path) -> None:
    """R4：步骤开始时用 mysqldump --single-transaction baton 只读备份正式库（仅作事后恢复参考）。"""
    out_sql_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        cfg.mysqldump_bin,
        "--single-transaction",
        "--routines",
        "--triggers",
        "--default-character-set=utf8mb4",
        "-h",
        cfg.db_host,
        "-P",
        str(cfg.db_port),
        "-u",
        cfg.db_user,
        cfg.db_name,
    ]
    env = build_subprocess_env({"MYSQL_PWD": cfg.db_password} if cfg.db_password else None)
    with open(out_sql_path, "wb") as out_f:
        proc = subprocess.run(
            cmd,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=out_f,
            stderr=subprocess.PIPE,
            timeout=120,
        )
    if proc.returncode != 0:
        err_txt = proc.stderr.decode("utf-8", errors="replace").strip()
        raise PipelineHaltError(4, "MYSQLDUMP_BACKUP_FAILED", f"mysqldump 备份正式库失败: {err_txt}")
    if not out_sql_path.is_file() or out_sql_path.stat().st_size == 0:
        raise PipelineHaltError(4, "MYSQLDUMP_BACKUP_EMPTY", f"mysqldump 备份文件为空: {out_sql_path}")


def parse_lsof_java_listeners(lsof_output: str) -> Dict[int, List[int]]:
    """解析 lsof -nP -iTCP -sTCP:LISTEN 输出中的全部 Java 监听进程及其监听端口集合。"""
    listeners: Dict[int, set[int]] = {}
    port_re = re.compile(r":(\d+)\s*\(LISTEN\)\s*$")
    for raw_ln in lsof_output.splitlines():
        ln = raw_ln.strip()
        if not ln or ln.startswith("COMMAND") or ln.startswith("lsof:"):
            continue
        parts = ln.split()
        if len(parts) < 9:
            continue
        cmd_name = parts[0].lower()
        if not cmd_name.startswith("java"):
            continue
        try:
            pid = int(parts[1])
        except ValueError:
            continue
        m = port_re.search(ln)
        if not m:
            continue
        port = int(m.group(1))
        listeners.setdefault(pid, set()).add(port)
    return {pid: sorted(ports) for pid, ports in sorted(listeners.items())}


def inspect_live_java_listeners() -> Dict[int, List[int]]:
    res = _run_cmd(["lsof", "-nP", "-iTCP", "-sTCP:LISTEN"], timeout=15)
    # 当全机没有任何监听匹配项时 lsof 可能返回 1 且 stdout 为空
    if res.returncode not in (0, 1):
        raise PipelineHaltError(4, "LSOF_EXEC_FAILED", f"lsof 执行失败 (rc={res.returncode}): {res.stderr.strip()}")
    return parse_lsof_java_listeners(res.stdout)


def verify_java_listeners_guard(
    listeners: Dict[int, List[int]],
    *,
    port_8080: int = 8080,
    expected_pid: Optional[int] = None,
) -> int:
    """R6：核对 8080 上恰好 1 个 Java 进程监听（若提供 expected_pid 则必须相等），且无其他遗留 Java 监听进程。"""
    pids_on_target = [pid for pid, ports in listeners.items() if port_8080 in ports]
    if len(pids_on_target) != 1:
        raise PipelineHaltError(
            4,
            "PORT_8080_LISTENER_INVALID",
            f"端口 {port_8080} 必须恰好有 1 个 Java 监听进程，实际: {pids_on_target} (全部 Java 监听: {listeners})",
        )
    pid = pids_on_target[0]
    if expected_pid is not None and pid != expected_pid:
        raise PipelineHaltError(
            4,
            "PORT_8080_PID_CHANGED",
            f"端口 {port_8080} 的 Java 进程号在调用期间发生变化: expected={expected_pid}, actual={pid}",
        )
    extra_java = {p: ports for p, ports in listeners.items() if p != pid}
    if extra_java:
        raise PipelineHaltError(
            4,
            "EXTRA_JAVA_LISTENER_DETECTED",
            f"检测到除 8080 服务 (PID={pid}) 外的遗留 Java 监听进程: {extra_java}",
        )
    return pid


def http_json_request(
    url: str,
    *,
    method: str = "GET",
    payload: Optional[Dict[str, Any]] = None,
    timeout_sec: float = 120.0,
) -> Tuple[int, Any, str]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    headers = {"Accept": "application/json"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            status = resp.status
            body_text = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as err:
        err_body = err.read().decode("utf-8", errors="replace")
        raise PipelineHaltError(4, "HTTP_CHECK_FAILED", f"{method} {url} 返回 HTTP {err.code}: {err_body[:300]}") from err
    except Exception as exc:
        raise PipelineHaltError(4, "HTTP_REQUEST_ERROR", f"{method} {url} 请求失败: {exc}") from exc

    parsed = None
    if body_text.strip():
        try:
            parsed = json.loads(body_text)
        except Exception:
            parsed = None
    return status, parsed, body_text


def restart_service_new_session(cfg: PipelineConfig, pre_pid: Optional[int] = None) -> Tuple[int, str]:
    """R6：以 start_new_session=True 执行 ./bin/restart.sh，确认唯一新 Java 进程监听 8080 且 /api/health 返回 200。"""
    restart_script = cfg.repo_root / "bin" / "restart.sh"
    if not restart_script.is_file():
        raise PipelineHaltError(4, "RESTART_SCRIPT_MISSING", f"服务脚本不存在: {restart_script}")

    res = _run_cmd([str(restart_script)], cwd=cfg.repo_root, timeout=300, new_session=True)
    combined = (res.stdout or "") + ("\n" + res.stderr if res.stderr else "")
    if res.returncode != 0:
        raise PipelineHaltError(
            4,
            "SERVICE_RESTART_FAILED",
            f"./bin/restart.sh 失败 (exit={res.returncode}，立即停机不修复不改库): {combined.strip()[-600:]}",
        )

    listeners = inspect_live_java_listeners()
    new_pid = verify_java_listeners_guard(listeners, port_8080=cfg.port_8080)
    if not is_pid_alive_via_ps(new_pid):
        raise PipelineHaltError(4, "SERVICE_PID_NOT_IN_PS", f"lsof 报告的 PID={new_pid} 在当次 ps 中不存在")
    if pre_pid is not None and new_pid == pre_pid:
        raise PipelineHaltError(
            4,
            "SERVICE_PID_UNCHANGED_AFTER_RESTART",
            f"./bin/restart.sh 后 8080 进程号未更新 (仍为 {new_pid})",
        )
    st, _, _ = http_json_request(f"{cfg.api_base}/api/health", timeout_sec=15.0)
    if st != 200:
        raise PipelineHaltError(4, "HEALTH_CHECK_NOT_200", f"GET /api/health 状态码非 200: {st}")
    return new_pid, combined.strip()


def ensure_8080_online(cfg: PipelineConfig) -> int:
    """R6：每次调用前确保 8080 在线并无遗留额外 Java 监听进程，返回当前 8080 PID。"""
    listeners = inspect_live_java_listeners()
    pids_on_8080 = [pid for pid, ports in listeners.items() if cfg.port_8080 in ports]
    if not pids_on_8080:
        new_pid, _ = restart_service_new_session(cfg, pre_pid=None)
        return new_pid
    pid = verify_java_listeners_guard(listeners, port_8080=cfg.port_8080)
    if not is_pid_alive_via_ps(pid):
        raise PipelineHaltError(4, "SERVICE_PID_NOT_IN_PS", f"PID={pid} 在当次 ps 中不存在")
    st, _, _ = http_json_request(f"{cfg.api_base}/api/health", timeout_sec=15.0)
    if st != 200:
        raise PipelineHaltError(4, "HEALTH_CHECK_NOT_200", f"GET /api/health 状态码非 200: {st}")
    return pid


def parse_surefire_summaries(log_text: str, expected_min_blocks: int = 1) -> List[Dict[str, int]]:
    """R2：解析 Maven Surefire 汇总行（[INFO] Results: 后的 Tests run: N, Failures: F, Errors: E, Skipped: S）。"""
    # 优先匹配 Results: 块后的汇总行；若单测直接传单行或无 Results: 头则退化匹配无 '-- in' 的汇总行
    summary_re = re.compile(
        r"Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)\s*$"
    )
    blocks: List[Dict[str, int]] = []
    for raw_ln in log_text.splitlines():
        ln = raw_ln.strip()
        if ln.startswith("[INFO]"):
            ln = ln[len("[INFO]"):].strip()
        m = summary_re.match(ln)
        if m:
            blocks.append({
                "tests_run": int(m.group(1)),
                "failures": int(m.group(2)),
                "errors": int(m.group(3)),
                "skipped": int(m.group(4)),
            })

    if len(blocks) < expected_min_blocks:
        raise ValueError(f"Surefire 汇总行数量不足: 期望至少 {expected_min_blocks} 段，实际 {len(blocks)} 段")
    for idx, blk in enumerate(blocks, 1):
        if blk["tests_run"] <= 0:
            raise ValueError(f"第 {idx} 段 Surefire 测试数为 0: {blk}")
        if blk["failures"] != 0 or blk["errors"] != 0:
            raise ValueError(f"第 {idx} 段 Surefire 存在失败或错误: {blk}")
    return blocks


def parse_casecheck_total_cases(log_text: str) -> int:
    """R2、R3：校验 casecheck 全量核对通过并提取报告的用例总数。"""
    lines = [ln.strip() for ln in log_text.splitlines() if ln.strip()]
    if not lines or lines[-1] != "全部通过":
        last_ln = lines[-1] if lines else "<empty>"
        raise ValueError(f"casecheck 末行不是 '全部通过'，实际为: {last_ln!r}")
    m = re.search(r"用例组\s+\d+\s+个，用例\s+(\d+)\s+个", log_text)
    if not m:
        raise ValueError("无法从 casecheck 输出中解析用例总数")
    return int(m.group(1))


_REGISTERED_GROUP_NAME_RE = re.compile(r"^TC-[A-Z0-9-]+$")


def _maven_version_sort_key(ver: str) -> Tuple[Tuple[int, ...], int, str]:
    base, sep, qualifier = ver.partition("-")
    nums = tuple(int(tok) if tok.isdigit() else -1 for tok in base.split("."))
    is_final = 0 if sep else 1
    return (nums, is_final, qualifier)


def derive_registered_workbench_cases(
    repo_root: pathlib.Path,
    *,
    registered_groups_override: Optional[Sequence[str]] = None,
) -> Tuple[int, List[str]]:
    """R3、DEC-20261217-01：从当前仓库机械推导 Java DefaultCapabilities.registry().registeredCaseGroups()
    已注册用例组列表及其对应的 TC-*.json 用例总数（与 WorkbenchCaseRepository.loadSnapshot() 同源对齐，支持 x.0 未注册用例过渡期）。
    """
    if registered_groups_override is not None:
        raw_groups = [str(g).strip() for g in registered_groups_override]
    else:
        jdk21_home = "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
        java_home = os.environ.get("JAVA_HOME") or (jdk21_home if os.path.isdir(jdk21_home) else "")
        java_bin = os.path.join(java_home, "bin", "java") if java_home else ""
        if not (java_bin and os.path.isfile(java_bin) and os.access(java_bin, os.X_OK)):
            java_bin = shutil.which("java") or ""
        if not java_bin:
            raise PipelineHaltError(7, "JAVA_BIN_MISSING", "未找到可执行 java 命令，无法推导已注册用例组")

        mvn_bin = shutil.which("mvn") or "/opt/maven/apache-maven-3.9.11/bin/mvn"
        mvn_env: Dict[str, str] = {}
        if java_home:
            mvn_env["JAVA_HOME"] = java_home
            mvn_env["PATH"] = (
                f"{java_home}/bin:/opt/maven/apache-maven-3.9.11/bin:/opt/homebrew/bin:/usr/local/bin:{os.environ.get('PATH', '')}"
            )

        classes_dir = repo_root / "server" / "target" / "classes"
        def_cls = classes_dir / "me" / "mzj" / "baton" / "lang" / "cases" / "DefaultCapabilities.class"
        java_src_root = repo_root / "server" / "src" / "main" / "java"
        lang_src = java_src_root / "me" / "mzj" / "baton" / "lang"
        need_compile = not def_cls.is_file()
        if not need_compile and lang_src.is_dir():
            for jf in lang_src.rglob("*.java"):
                target_cls = classes_dir / jf.relative_to(java_src_root).with_suffix(".class")
                if not target_cls.is_file() or jf.stat().st_mtime > target_cls.stat().st_mtime:
                    need_compile = True
                    break
        if need_compile:
            comp_res = _run_cmd(
                [mvn_bin, "-f", "server/pom.xml", "compile", "-q"],
                cwd=repo_root,
                env_extra=mvn_env or None,
                timeout=300,
            )
            if comp_res.returncode != 0 or not def_cls.is_file():
                detail = (comp_res.stderr or comp_res.stdout or "").strip()[-400:]
                raise PipelineHaltError(
                    4,
                    "DERIVE_REGISTERED_COMPILE_FAILED",
                    f"编译 server/pom.xml 以推导已注册用例组失败: {detail}",
                )

        preferred_jar_names: Dict[str, str] = {}
        fat_jar = repo_root / "server" / "target" / "baton-0.0.1-SNAPSHOT.jar"
        if fat_jar.is_file():
            try:
                with zipfile.ZipFile(fat_jar, "r") as zf:
                    for zname in zf.namelist():
                        if zname.startswith("BOOT-INF/lib/jackson-") and zname.endswith(".jar"):
                            bname = os.path.basename(zname)
                            for art in ("jackson-databind", "jackson-core", "jackson-annotations"):
                                if bname.startswith(art + "-"):
                                    preferred_jar_names[art] = bname
            except Exception:
                pass

        m2_jackson = pathlib.Path.home() / ".m2" / "repository" / "com" / "fasterxml" / "jackson" / "core"
        fast_cp_parts: Optional[List[str]] = [str(classes_dir)]
        for art in ("jackson-databind", "jackson-core", "jackson-annotations"):
            art_dir = m2_jackson / art
            chosen: Optional[pathlib.Path] = None
            if art_dir.is_dir():
                pref_name = preferred_jar_names.get(art)
                all_jars = sorted(
                    (
                        p
                        for p in art_dir.rglob(f"{art}-*.jar")
                        if not p.name.endswith("-sources.jar")
                        and not p.name.endswith("-javadoc.jar")
                        and not p.name.endswith("-tests.jar")
                    ),
                    key=lambda p: (_maven_version_sort_key(p.parent.name), p.name),
                )
                if pref_name:
                    for p in all_jars:
                        if p.name == pref_name:
                            chosen = p
                            break
                if chosen is None and all_jars:
                    chosen = all_jars[-1]
            if chosen is None:
                fast_cp_parts = None
                break
            assert fast_cp_parts is not None
            fast_cp_parts.append(str(chosen))

        probe_dir = pathlib.Path(f"/tmp/baton-reg-probe-{os.getpid()}-{time.time_ns()}")
        safe_remove_tmp_baton_dir(probe_dir)
        probe_dir.mkdir(parents=True, exist_ok=True)
        try:
            probe_java = probe_dir / "RegisteredGroupsProbe.java"
            probe_java.write_text(
                "import me.mzj.baton.lang.cases.DefaultCapabilities;\n"
                "public class RegisteredGroupsProbe {\n"
                "    public static void main(String[] args) {\n"
                "        for (String g : DefaultCapabilities.registry().registeredCaseGroups()) {\n"
                "            System.out.println(g);\n"
                "        }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            probe_env = {"JAVA_HOME": java_home} if java_home else None
            probe_res = None
            if fast_cp_parts is not None:
                probe_res = _run_cmd(
                    [java_bin, "-cp", ":".join(fast_cp_parts), str(probe_java)],
                    cwd=repo_root,
                    env_extra=probe_env,
                    timeout=60,
                )
            if probe_res is None or probe_res.returncode != 0:
                cp_file = probe_dir / "runtime.cp"
                cp_build = _run_cmd(
                    [
                        mvn_bin,
                        "-f",
                        "server/pom.xml",
                        "dependency:build-classpath",
                        "-Dmdep.includeScope=runtime",
                        f"-Dmdep.outputFile={cp_file}",
                        "-q",
                    ],
                    cwd=repo_root,
                    env_extra=mvn_env or None,
                    timeout=180,
                )
                if cp_build.returncode != 0 or not cp_file.is_file():
                    err_tail = (
                        (probe_res.stderr or probe_res.stdout or "") if probe_res is not None else ""
                    ).strip()[-200:]
                    mvn_tail = (cp_build.stderr or cp_build.stdout or "").strip()[-200:]
                    raise PipelineHaltError(
                        7,
                        "DERIVE_REGISTERED_CLASSPATH_FAILED",
                        f"构建推导已注册用例组的运行类路径失败: probe={err_tail} | mvn={mvn_tail}",
                    )
                runtime_cp = cp_file.read_text(encoding="utf-8").strip()
                full_cp = f"{classes_dir}:{runtime_cp}" if runtime_cp else str(classes_dir)
                probe_res = _run_cmd(
                    [java_bin, "-cp", full_cp, str(probe_java)],
                    cwd=repo_root,
                    env_extra=probe_env,
                    timeout=60,
                )
            if probe_res.returncode != 0:
                err_tail = (probe_res.stderr or probe_res.stdout or "").strip()[-400:]
                raise PipelineHaltError(
                    7,
                    "DERIVE_REGISTERED_GROUPS_FAILED",
                    f"通过 DefaultCapabilities 推导已注册用例组失败 (rc={probe_res.returncode}): {err_tail}",
                )
            raw_groups = [ln.strip() for ln in probe_res.stdout.splitlines() if ln.strip()]
        finally:
            safe_remove_tmp_baton_dir(probe_dir)

    if not raw_groups:
        raise PipelineHaltError(7, "DERIVED_REGISTERED_GROUPS_EMPTY", "推导得到的 Java 已注册用例组列表为空")

    lang_dir = repo_root / "server" / "src" / "test" / "resources" / "lang"
    if not lang_dir.is_dir():
        raise PipelineHaltError(7, "LANG_CASES_DIR_MISSING", f"找不到语言用例目录: {lang_dir}")

    ordered_groups: List[str] = []
    seen_groups: set[str] = set()
    seen_case_ids: Dict[str, str] = {}
    total_cases = 0

    for g in raw_groups:
        if not _REGISTERED_GROUP_NAME_RE.match(g):
            raise PipelineHaltError(
                7,
                "REGISTERED_GROUP_NAME_INVALID",
                f"白名单拒绝非法的已注册用例组名称: {g!r}",
            )
        if g in seen_groups:
            raise PipelineHaltError(
                7,
                "REGISTERED_GROUP_DUPLICATE",
                f"白名单拒绝重复的已注册用例组名称: {g!r}",
            )
        seen_groups.add(g)
        ordered_groups.append(g)

        case_file = lang_dir / f"{g}.json"
        if not case_file.is_file():
            raise PipelineHaltError(4, "REGISTERED_CASE_FILE_MISSING", f"找不到已注册用例组文件: {case_file}")
        try:
            group_obj = json.loads(case_file.read_text(encoding="utf-8"))
        except Exception as exc:
            raise PipelineHaltError(4, "REGISTERED_CASE_FILE_INVALID", f"读取已注册用例组文件失败 ({case_file}): {exc}") from exc
        if not isinstance(group_obj, dict) or group_obj.get("group") != g:
            raise PipelineHaltError(
                4,
                "REGISTERED_CASE_GROUP_MISMATCH",
                f"已注册用例组文件 group 字段不匹配 ({case_file}): expected={g!r}, actual={group_obj.get('group') if isinstance(group_obj, dict) else None!r}",
            )
        cases = group_obj.get("cases")
        if not isinstance(cases, list):
            raise PipelineHaltError(4, "REGISTERED_CASES_NOT_LIST", f"已注册用例组文件 cases 不是数组: {case_file}")
        for idx, item in enumerate(cases):
            if not isinstance(item, dict) or not isinstance(item.get("id"), str) or not item["id"].strip():
                raise PipelineHaltError(
                    4,
                    "REGISTERED_CASE_ITEM_INVALID",
                    f"已注册用例组 {g} 第 {idx} 项缺少合法字符串 id",
                )
            cid = item["id"].strip()
            prev_g = seen_case_ids.get(cid)
            if prev_g is not None:
                raise PipelineHaltError(
                    4,
                    "REGISTERED_CASE_ID_DUPLICATE",
                    f"已注册用例编号重复: {cid}（同时出现在 {prev_g} 与 {g}）",
                )
            seen_case_ids[cid] = g
            total_cases += 1

    if total_cases <= 0:
        raise PipelineHaltError(7, "DERIVED_REGISTERED_CASES_ZERO", f"已注册用例组 {ordered_groups} 总用例数为 0")

    return total_cases, ordered_groups


def derive_latest_flyway_version(repo_root: pathlib.Path) -> str:
    """R3：从 server/src/main/resources/db/migration 中推导最大 Flyway V 号。"""
    mig_dir = repo_root / "server" / "src" / "main" / "resources" / "db" / "migration"
    if not mig_dir.is_dir():
        raise PipelineHaltError(7, "MIGRATION_DIR_MISSING", f"Flyway 迁移目录不存在: {mig_dir}")
    ver_re = re.compile(r"^V(\d+)__.+\.sql$")
    versions: List[int] = []
    for f in mig_dir.iterdir():
        if f.is_file():
            m = ver_re.match(f.name)
            if m:
                versions.append(int(m.group(1)))
    if not versions:
        raise PipelineHaltError(7, "NO_FLYWAY_MIGRATIONS", f"迁移目录 {mig_dir} 中未找到 V*__*.sql")
    return str(max(versions))


def has_new_flyway_migrations(repo_or_wt: pathlib.Path, base_sha: str, head_sha: str) -> bool:
    res = _run_cmd([
        "git",
        "-C",
        str(repo_or_wt),
        "-c",
        "core.quotePath=false",
        "diff",
        "--name-status",
        "-M",
        "-z",
        f"{base_sha}..{head_sha}",
        "--",
        "server/src/main/resources/db/migration/",
    ])
    if res.returncode != 0:
        raise PipelineHaltError(4, "GIT_DIFF_MIGRATION_FAILED", res.stderr.strip())
    entries = parse_git_diff_name_status_z(res.stdout)
    return any(rel_p.endswith(".sql") for _, rel_p in entries)


def verify_report_has_discrepancy_section(markdown_text: str, label: str = "") -> None:
    if ("与方案不一致之处" not in markdown_text) and ("与提示不一致之处" not in markdown_text):
        prefix = f"{label}: " if label else ""
        raise PipelineHaltError(
            4,
            "REPORT_MISSING_DISCREPANCY_SECTION",
            f"{prefix}角色回报缺少必修的“与方案不一致之处”或“与提示不一致之处”章节",
        )
