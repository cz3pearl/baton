#!/usr/bin/env python3
"""工作树生命周期管理与 /tmp/baton-* 前缀断言安全目录删除（全程严禁使用递归强制删除 shell 命令）。"""

from __future__ import annotations

import os
import pathlib
import subprocess
from typing import Optional, Tuple

from .config import PipelineHaltError, build_subprocess_env, step_slug

ALLOWED_TMP_PREFIXES = ("/tmp/baton-", "/private/tmp/baton-")


def safe_remove_tmp_baton_dir(target: pathlib.Path | str) -> None:
    """只允许递归删除 /tmp/baton- 开头的临时目录，并在代码里强制断言原始路径与真实路径前缀。"""
    raw_str = str(target)
    if not any(raw_str.startswith(pref) for pref in ALLOWED_TMP_PREFIXES):
        raise ValueError(f"安全护栏拒绝删除非 /tmp/baton- 前缀路径: {raw_str!r}")
    raw_pref = next(pref for pref in ALLOWED_TMP_PREFIXES if raw_str.startswith(pref))
    if not raw_str[len(raw_pref):].strip("/"):
        raise ValueError(f"安全护栏拒绝删除无具体子名的前缀目录: {raw_str!r}")
    # 拒绝包含 .. 的路径穿越
    norm_parts = pathlib.PurePosixPath(raw_str).parts
    if ".." in norm_parts:
        raise ValueError(f"安全护栏拒绝包含 '..' 的路径: {raw_str!r}")

    p = pathlib.Path(raw_str)
    if not p.exists() and not p.is_symlink():
        return
    if p.is_symlink():
        raise ValueError(f"安全护栏拒绝把符号链接作为临时根目录删除: {raw_str!r}")

    real_str = os.path.realpath(raw_str)
    if not any(real_str.startswith(pref) for pref in ALLOWED_TMP_PREFIXES):
        raise ValueError(f"安全护栏拒绝删除真实路径不在 /tmp/baton- 下的目录: {real_str!r}")
    # 确保前缀后还有非空后缀（例如 /tmp/baton-x，而不只是 /tmp/baton-）
    matched_pref = next(pref for pref in ALLOWED_TMP_PREFIXES if real_str.startswith(pref))
    suffix = real_str[len(matched_pref):].strip("/")
    if not suffix:
        raise ValueError(f"安全护栏拒绝删除无具体子名的前缀目录: {real_str!r}")

    _unlink_tree_pure_python(pathlib.Path(real_str))


def _unlink_tree_pure_python(root: pathlib.Path) -> None:
    if root.is_symlink() or root.is_file():
        root.unlink()
        return
    for entry in list(root.iterdir()):
        if entry.is_symlink() or entry.is_file():
            entry.unlink()
        elif entry.is_dir():
            _unlink_tree_pure_python(entry)
        else:
            entry.unlink()
    root.rmdir()


def _run_git(repo_or_wt: pathlib.Path, args: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", "-C", str(repo_or_wt)] + args,
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )


def prepare_detached_worktree(repo_root: pathlib.Path, wt_name: str, target_sha: str) -> pathlib.Path:
    """创建或重置只读/验证用分离头工作树（review-ro、dryrun-ro、suite-<slug>、review-verify）。"""
    wt_dir = repo_root / ".worktrees" / wt_name
    wt_dir.parent.mkdir(parents=True, exist_ok=True)
    _run_git(repo_root, ["worktree", "prune"])

    if wt_dir.exists():
        # 先清理可能残留的未跟踪文件并强制移除旧分离头工作树，再按 target_sha 全新检出
        _run_git(wt_dir, ["clean", "-fd"])
        rm_res = _run_git(repo_root, ["worktree", "remove", "--force", str(wt_dir)])
        if rm_res.returncode != 0:
            raise PipelineHaltError(
                4,
                "WORKTREE_RESET_FAILED",
                f"移除旧分离头工作树 {wt_dir} 失败: {rm_res.stderr.strip()}",
            )

    add_res = _run_git(repo_root, ["worktree", "add", "--detach", str(wt_dir), target_sha])
    if add_res.returncode != 0:
        raise PipelineHaltError(
            4,
            "WORKTREE_CREATE_FAILED",
            f"创建分离头工作树 {wt_dir} ({target_sha}) 失败: {add_res.stderr.strip()}",
        )
    return wt_dir


def prepare_step_worktree(
    repo_root: pathlib.Path,
    step_id: str,
    base_main_sha: str,
    allow_existing_clean: bool = False,
    expected_head_sha: Optional[str] = None,
) -> Tuple[pathlib.Path, str]:
    """创建或复用步骤实施工作树 .worktrees/step-<slug>（分支 step-<slug>），严格核对分支头等于期望提交。"""
    slug = step_slug(step_id)
    branch_name = f"step-{slug}"
    expected_sha = expected_head_sha if expected_head_sha is not None else base_main_sha
    wt_dir = repo_root / ".worktrees" / branch_name
    wt_dir.parent.mkdir(parents=True, exist_ok=True)
    _run_git(repo_root, ["worktree", "prune"])

    if wt_dir.exists():
        st = _run_git(wt_dir, ["status", "--porcelain"])
        head_res = _run_git(wt_dir, ["rev-parse", "HEAD"])
        br_res = _run_git(wt_dir, ["symbolic-ref", "--short", "HEAD"])
        if not allow_existing_clean:
            if (
                st.returncode == 0
                and st.stdout.strip() == ""
                and head_res.returncode == 0
                and head_res.stdout.strip() == expected_sha
                and br_res.returncode == 0
                and br_res.stdout.strip() == branch_name
            ):
                return wt_dir, branch_name
            raise PipelineHaltError(
                7,
                "STEP_WORKTREE_ALREADY_EXISTS",
                f"步骤工作树 {wt_dir} 已存在且不在干净基线状态，拒绝覆盖",
            )
        if st.returncode != 0 or st.stdout.strip() != "":
            raise PipelineHaltError(
                7,
                "STEP_WORKTREE_DIRTY",
                f"步骤工作树 {wt_dir} 存在未提交改动: {st.stdout.strip()}",
            )
        if br_res.returncode != 0 or br_res.stdout.strip() != branch_name:
            raise PipelineHaltError(
                7,
                "STEP_WORKTREE_BRANCH_MISMATCH",
                f"步骤工作树 {wt_dir} 当前分支 ({br_res.stdout.strip()!r}) 不等于 {branch_name!r}",
            )
        actual_head = head_res.stdout.strip() if head_res.returncode == 0 else ""
        if head_res.returncode != 0 or actual_head != expected_sha:
            raise PipelineHaltError(
                7,
                "STEP_BRANCH_ALREADY_EXISTS",
                f"步骤工作树 {wt_dir} 当前分支头 ({actual_head}) 不等于期望头 {expected_sha}",
            )
        return wt_dir, branch_name

    # 检查本地是否已有同名分支（show-ref --verify --quiet 按白名单校验退出码：0=存在，1=不存在，其他=错误）
    br_check = _run_git(repo_root, ["show-ref", "--verify", "--quiet", f"refs/heads/{branch_name}"])
    if br_check.returncode == 0:
        br_rev = _run_git(repo_root, ["rev-parse", "--verify", f"refs/heads/{branch_name}"])
        br_sha = br_rev.stdout.strip() if br_rev.returncode == 0 else ""
        if br_rev.returncode != 0 or not br_sha:
            raise PipelineHaltError(
                7,
                "STEP_BRANCH_SHOW_REF_FAILED",
                f"解析本地分支 refs/heads/{branch_name} 哈希失败 (rc={br_rev.returncode}): {br_rev.stderr.strip()}",
            )
        if br_sha != expected_sha:
            raise PipelineHaltError(
                7,
                "STEP_BRANCH_ALREADY_EXISTS",
                f"本地分支 {branch_name} 已存在 ({br_sha}) 且不等于期望头 {expected_sha}",
            )
        add_res = _run_git(repo_root, ["worktree", "add", str(wt_dir), branch_name])
    elif br_check.returncode == 1:
        if expected_sha != base_main_sha:
            raise PipelineHaltError(
                7,
                "STEP_BRANCH_MISSING_FOR_EXPECTED_HEAD",
                f"本地分支 {branch_name} 不存在，无法检出期望头 {expected_sha} (base_main_sha={base_main_sha})",
            )
        add_res = _run_git(repo_root, ["worktree", "add", "-b", branch_name, str(wt_dir), base_main_sha])
    else:
        raise PipelineHaltError(
            7,
            "STEP_BRANCH_SHOW_REF_FAILED",
            f"检查本地分支 refs/heads/{branch_name} 失败 (rc={br_check.returncode}): {br_check.stderr.strip()}",
        )

    if add_res.returncode != 0:
        raise PipelineHaltError(
            4,
            "STEP_WORKTREE_CREATE_FAILED",
            f"创建步骤工作树 {wt_dir} 失败: {add_res.stderr.strip()}",
        )
    return wt_dir, branch_name


def remove_worktree_if_exists(repo_root: pathlib.Path, wt_dir: pathlib.Path, force: bool = False) -> None:
    if not wt_dir.exists():
        _run_git(repo_root, ["worktree", "prune"])
        return
    args = ["worktree", "remove"]
    if force:
        args.append("--force")
    args.append(str(wt_dir))
    res = _run_git(repo_root, args)
    if res.returncode != 0:
        raise PipelineHaltError(
            4,
            "WORKTREE_REMOVE_FAILED",
            f"移除工作树 {wt_dir} 失败: {res.stderr.strip()}",
        )
