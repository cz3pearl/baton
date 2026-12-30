#!/usr/bin/env python3
"""VERIFY_SUITE 全套验证执行器、需求单脚本建单与回写（R1）、以及合入三段（R2/R3/R4/R6）。"""

from __future__ import annotations

from dataclasses import dataclass
import json
import os
import pathlib
import subprocess
import time
from typing import Any, Dict, List, Optional, Sequence, Tuple

from .config import (
    CASECHECK_CMD,
    DELIVERY_NOTE_FORMAT,
    DELIVERY_NOTE_MAX_BYTES,
    RETRY_GIT_DELAY_SEC,
    RETRY_GIT_MAX_RETRIES,
    PipelineConfig,
    PipelineHaltError,
    PlanStepInfo,
    build_requirement_raw_text,
    build_subprocess_env,
    delivery_note_rel,
    step_slug,
    step_underscore,
)
from .guards import (
    capture_db_snapshot,
    check_protected_paths,
    derive_latest_flyway_version,
    derive_registered_workbench_cases,
    ensure_8080_online,
    git_fetch_origin,
    http_json_request,
    inspect_live_java_listeners,
    parse_casecheck_total_cases,
    parse_surefire_summaries,
    restart_service_new_session,
    verify_db_snapshot_unchanged,
    verify_java_listeners_guard,
    verify_main_anchored,
    verify_no_temp_check_databases,
    verify_post_restart_db_snapshot,
)
from .worktrees import prepare_detached_worktree, remove_worktree_if_exists


@dataclass
class SuiteCommands:
    """允许在单测中注入轻量命令替代完整 Maven 构建，生产环境使用默认真实命令。"""

    check_sh_cmd: Optional[List[str]] = None
    mysql_mvn_cmd_builder: Optional[Any] = None
    casecheck_cmd: Optional[List[str]] = None


@dataclass
class SuiteRunOutcome:
    passed: bool
    suite_sha: str
    summary_path: pathlib.Path
    failure_markdown: str
    casecheck_total_cases: int


def _build_maven_env() -> Dict[str, str]:
    extra: Dict[str, str] = {}
    jdk21 = "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home"
    if not os.environ.get("JAVA_HOME") and os.path.isdir(jdk21):
        extra["JAVA_HOME"] = jdk21
    java_bin = f"{extra.get('JAVA_HOME', os.environ.get('JAVA_HOME', ''))}/bin:" if (extra.get("JAVA_HOME") or os.environ.get("JAVA_HOME")) else ""
    extra["PATH"] = f"{java_bin}/opt/maven/apache-maven-3.9.11/bin:/opt/homebrew/bin:/usr/local/bin:{os.environ.get('PATH', '')}"
    return build_subprocess_env(extra)


def _mysql_admin_exec(cfg: PipelineConfig, sql: str) -> None:
    cmd = [
        cfg.mysql_bin,
        "-h",
        cfg.db_host,
        "-P",
        str(cfg.db_port),
        "-u",
        cfg.db_user,
        "--default-character-set=utf8mb4",
        "-e",
        sql,
    ]
    env = build_subprocess_env({"MYSQL_PWD": cfg.db_password} if cfg.db_password else None)
    res = subprocess.run(
        cmd,
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
    )
    if res.returncode != 0:
        raise PipelineHaltError(4, "TEMP_MYSQL_ADMIN_FAILED", f"临时库管理 SQL 执行失败: {res.stderr.strip()}")


def create_step_requirement_ticket(
    cfg: PipelineConfig,
    *,
    run_id: str,
    step_info: PlanStepInfo,
) -> str:
    """R1：步骤开始时由调度脚本建单并置为 IN_PROGRESS（会话编号 auto-<run_id>-<step_id>）。"""
    req_cli = cfg.repo_root / "scripts" / "req-cli.py"
    if not req_cli.is_file():
        raise PipelineHaltError(4, "REQ_CLI_MISSING", f"找不到 req-cli.py: {req_cli}")

    raw_text = build_requirement_raw_text(step_info)
    conv_id = f"auto-{run_id}-{step_info.step_id}"
    env = build_subprocess_env({"BATON_API_BASE": cfg.api_base})

    r_create = subprocess.run(
        [
            "python3",
            "-I",
            str(req_cli),
            "create",
            "--raw",
            raw_text,
            "--conversation-id",
            conv_id,
        ],
        cwd=str(cfg.repo_root),
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
    )
    if r_create.returncode != 0:
        raise PipelineHaltError(4, "REQ_CREATE_FAILED", f"脚本建单失败: {r_create.stderr.strip()}")

    try:
        created_obj = json.loads(r_create.stdout.strip())
        req_code = created_obj.get("reqCode") or (created_obj.get("requirement") or {}).get("reqCode")
    except Exception as exc:
        raise PipelineHaltError(7, "REQ_CREATE_OUTPUT_INVALID", f"解析 req-cli create 输出失败: {exc}") from exc

    if not isinstance(req_code, str) or not req_code.strip():
        raise PipelineHaltError(7, "REQ_CODE_EMPTY", f"req-cli create 未返回 reqCode: {r_create.stdout.strip()}")
    req_code = req_code.strip()

    spec_text = f"自动推进计划第 {step_info.step_id} 步：{step_info.what_to_do}"
    r_upd = subprocess.run(
        [
            "python3",
            "-I",
            str(req_cli),
            "update",
            "--code",
            req_code,
            "--spec",
            spec_text,
            "--status",
            "IN_PROGRESS",
        ],
        cwd=str(cfg.repo_root),
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
    )
    if r_upd.returncode != 0:
        raise PipelineHaltError(4, "REQ_UPDATE_IN_PROGRESS_FAILED", f"更新需求单 {req_code} 失败: {r_upd.stderr.strip()}")
    return req_code


def complete_step_requirement_ticket(
    cfg: PipelineConfig,
    *,
    req_code: str,
    step_id: str,
    base_main_sha: str,
    merged_sha: str,
) -> Dict[str, Any]:
    """R1：合入只读核对通过后由调度脚本回写 COMPLETED 与提交号。"""
    req_cli = cfg.repo_root / "scripts" / "req-cli.py"
    delivery = f"自动推进完成计划第 {step_id} 步并快进合入 main ({base_main_sha[:7]}..{merged_sha})"
    env = build_subprocess_env({"BATON_API_BASE": cfg.api_base})
    res = subprocess.run(
        [
            "python3",
            "-I",
            str(req_cli),
            "update",
            "--code",
            req_code,
            "--status",
            "COMPLETED",
            "--delivery",
            delivery,
        ],
        cwd=str(cfg.repo_root),
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
    )
    if res.returncode != 0:
        raise PipelineHaltError(4, "REQ_COMPLETE_FAILED", f"回写需求单 {req_code} COMPLETED 失败: {res.stderr.strip()}")
    try:
        return json.loads(res.stdout.strip())
    except Exception:
        return {"raw": res.stdout.strip()}


def _reject_duplicate_json_keys(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
    obj: Dict[str, Any] = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError(f"JSON 对象中出现重复键 {key!r}")
        obj[key] = value
    return obj


def check_delivery_note(worktree: pathlib.Path, step_id: str) -> Optional[str]:
    """本步交付说明机械核对（白名单）：通过返回 None，否则返回失败原因。

    只认：工作树内的普通文件（本身及上级目录都不是指向工作树外的链接）、不超过上限的 UTF-8 文本、
    无重复键的 JSON 对象、`format` 与 `step` 两项精确相等。其余内容由格式自带的 mvn test 完整核对。
    """
    rel = delivery_note_rel(step_id)
    path = worktree / rel
    if path.is_symlink():
        return f"`{rel}` 是符号链接，交付说明必须是普通文件"
    if not path.is_file():
        return f"缺少本步交付说明 `{rel}`（格式见 `docs/design/build-progress.md`）"
    try:
        inside = path.resolve().is_relative_to(worktree.resolve())
    except OSError as err:
        return f"无法解析 `{rel}` 的真实路径：{err}"
    if not inside:
        return f"`{rel}` 解析到工作树之外，交付说明必须是工作树内的普通文件"
    size = path.stat().st_size
    if size > DELIVERY_NOTE_MAX_BYTES:
        return f"`{rel}` 大小 {size} 字节，超过上限 {DELIVERY_NOTE_MAX_BYTES} 字节"
    try:
        text = path.read_bytes().decode("utf-8")
    except UnicodeDecodeError as err:
        return f"`{rel}` 不是 UTF-8 文本：{err}"
    try:
        obj = json.loads(text, object_pairs_hook=_reject_duplicate_json_keys)
    except ValueError as err:
        return f"`{rel}` 不是合法 JSON：{err}"
    if not isinstance(obj, dict):
        return f"`{rel}` 顶层必须是 JSON 对象"
    fmt = obj.get("format")
    if fmt != DELIVERY_NOTE_FORMAT:
        return f"`{rel}` 的 format 必须为 {DELIVERY_NOTE_FORMAT!r}，实际为 {fmt!r}"
    st = obj.get("step")
    if st != step_id:
        return f"`{rel}` 的 step 必须为 {step_id!r}，实际为 {st!r}"
    return None


def run_verify_suite(
    cfg: PipelineConfig,
    *,
    step_id: str,
    step_dir: pathlib.Path,
    round_num: int,
    suite_cmds: Optional[SuiteCommands] = None,
    skip_live_env_guards: bool = False,
) -> SuiteRunOutcome:
    """R2：在独立分离头工作树 .worktrees/suite-<slug> 检出 origin/step-<slug>，亲自运行全套验证。"""
    cmds = suite_cmds or SuiteCommands()
    slug = step_slug(step_id)
    branch_name = f"step-{slug}"
    git_fetch_origin(
        cfg.repo_root,
        retry_delay_sec=cfg.retry_git_delay_sec,
        max_retries=cfg.retry_git_max_retries,
    )

    rem_res = subprocess.run(
        ["git", "-C", str(cfg.repo_root), "rev-parse", f"refs/remotes/origin/{branch_name}"],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if rem_res.returncode != 0:
        raise PipelineHaltError(4, "SUITE_REMOTE_BRANCH_MISSING", f"找不到 origin/{branch_name}: {rem_res.stderr.strip()}")
    suite_sha = rem_res.stdout.strip()

    suite_wt = prepare_detached_worktree(cfg.repo_root, f"suite-{slug}", suite_sha)

    pre_8080_pid: Optional[int] = None
    pre_db: Optional[Dict[str, Any]] = None
    if not skip_live_env_guards:
        pre_8080_pid = ensure_8080_online(cfg)
        verify_no_temp_check_databases(cfg, label="VERIFY_SUITE 开始前")
        pre_db = capture_db_snapshot(cfg)

    step_dir.mkdir(parents=True, exist_ok=True)
    check_log_path = step_dir / f"05b-suite-r{round_num}-check.log"
    mysql_log_path = step_dir / f"05b-suite-r{round_num}-mysql.log"
    cc_log_path = step_dir / f"05b-suite-r{round_num}-casecheck.log"
    summary_path = step_dir / f"05b-suite-r{round_num}.json"

    mvn_env = _build_maven_env()
    failures: List[str] = []
    check_blocks: List[Dict[str, int]] = []
    mysql_blocks: List[Dict[str, int]] = []
    cc_total = 0

    # 1. ./bin/check.sh
    check_cmd = cmds.check_sh_cmd or [str(suite_wt / "bin" / "check.sh")]
    r_chk = subprocess.run(
        check_cmd,
        cwd=str(suite_wt),
        env=mvn_env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=1800,
    )
    check_log_path.write_text(r_chk.stdout, encoding="utf-8")
    if r_chk.returncode != 0:
        failures.append(f"1. `./bin/check.sh` 退出码 `{r_chk.returncode}`（日志：`{check_log_path}`）")
    else:
        try:
            check_blocks = parse_surefire_summaries(r_chk.stdout, expected_min_blocks=2)
        except ValueError as err:
            failures.append(f"1. `./bin/check.sh` Surefire 汇总行校验未通过：{err}（日志：`{check_log_path}`）")

    # 2. 临时库 baton_check_auto_<u_slug> 上的 @Tag("mysql") 测试
    temp_db_name = f"baton_check_auto_{step_underscore(step_id)}"
    if cmds.mysql_mvn_cmd_builder is not None:
        mysql_cmd = cmds.mysql_mvn_cmd_builder(temp_db_name, suite_wt)
    else:
        jdbc_url = (
            f"jdbc:mysql://{cfg.db_host}:{cfg.db_port}/{temp_db_name}"
            "?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
        )
        mysql_cmd = [
            "mvn",
            "-f",
            "server/pom.xml",
            "test",
            "-Dgroups=mysql",
            "-Dsurefire.excludedGroups=ui-smoke",
            f"-Dbaton.mysql.test.url={jdbc_url}",
            f"-Dbaton.mysql.test.username={cfg.db_user}",
        ]
        if cfg.db_password:
            mysql_cmd.append(f"-Dbaton.mysql.test.password={cfg.db_password}")

    if not skip_live_env_guards:
        _mysql_admin_exec(
            cfg,
            f"DROP DATABASE IF EXISTS `{temp_db_name}`; "
            f"CREATE DATABASE `{temp_db_name}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;",
        )
    try:
        r_my = subprocess.run(
            mysql_cmd,
            cwd=str(suite_wt),
            env=mvn_env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=1200,
        )
        mysql_log_path.write_text(r_my.stdout, encoding="utf-8")
        if r_my.returncode != 0:
            failures.append(f"2. 临时库 `{temp_db_name}` `@Tag(\"mysql\")` 测试退出码 `{r_my.returncode}`（日志：`{mysql_log_path}`）")
        else:
            try:
                mysql_blocks = parse_surefire_summaries(r_my.stdout, expected_min_blocks=1)
            except ValueError as err:
                failures.append(f"2. `@Tag(\"mysql\")` Surefire 汇总行校验未通过：{err}（日志：`{mysql_log_path}`）")
    finally:
        if not skip_live_env_guards:
            _mysql_admin_exec(cfg, f"DROP DATABASE IF EXISTS `{temp_db_name}`;")
            verify_no_temp_check_databases(cfg, label="VERIFY_SUITE 临时库清理后")

    # 3. casecheck 全量核对完整命令
    cc_cmd = cmds.casecheck_cmd or list(CASECHECK_CMD)
    r_cc = subprocess.run(
        cc_cmd,
        cwd=str(suite_wt),
        env=mvn_env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=300,
    )
    cc_log_path.write_text(r_cc.stdout, encoding="utf-8")
    if r_cc.returncode != 0:
        failures.append(f"3. casecheck 全量核对退出码 `{r_cc.returncode}`（日志：`{cc_log_path}`）")
    else:
        try:
            cc_total = parse_casecheck_total_cases(r_cc.stdout)
        except ValueError as err:
            failures.append(f"3. casecheck 全量核对输出校验未通过：{err}（日志：`{cc_log_path}`）")

    # 4. 本步交付说明（docs/delivery/<步骤>.json）：缺失或 format/step 不符计为失败项，交给修正轮补齐
    note_err = check_delivery_note(suite_wt, step_id)
    if note_err is not None:
        failures.append(f"4. 交付说明核对未通过：{note_err}")

    # 5. 环境与工作区护栏（任何污染直接停机）
    st_res = subprocess.run(
        ["git", "-C", str(suite_wt), "status", "--porcelain"],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if st_res.returncode != 0 or st_res.stdout.strip() != "":
        raise PipelineHaltError(
            4,
            "SUITE_WORKTREE_DIRTY",
            f"VERIFY_SUITE 运行后验证工作树产生了未跟踪或修改文件: {st_res.stdout.strip()}",
        )

    if not skip_live_env_guards and pre_db is not None and pre_8080_pid is not None:
        verify_db_snapshot_unchanged(pre_db, capture_db_snapshot(cfg), label="VERIFY_SUITE 结束后")
        verify_java_listeners_guard(
            inspect_live_java_listeners(),
            port_8080=cfg.port_8080,
            expected_pid=pre_8080_pid,
        )

    passed = len(failures) == 0
    summary_obj = {
        "step_id": step_id,
        "round": round_num,
        "suite_sha": suite_sha,
        "passed": passed,
        "failures": failures,
        "check_surefire_blocks": check_blocks,
        "mysql_surefire_blocks": mysql_blocks,
        "casecheck_total_cases": cc_total,
        "delivery_note": delivery_note_rel(step_id),
        "logs": {
            "check_sh": str(check_log_path),
            "mysql_tag": str(mysql_log_path),
            "casecheck": str(cc_log_path),
        },
    }
    summary_path.write_text(json.dumps(summary_obj, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    failure_md = "\n".join(f"- {item}" for item in failures)
    return SuiteRunOutcome(
        passed=passed,
        suite_sha=suite_sha,
        summary_path=summary_path,
        failure_markdown=failure_md,
        casecheck_total_cases=cc_total,
    )


def verify_merge_stage1_cleanup(
    repo_root: pathlib.Path,
    worktrees_dir: pathlib.Path,
    slug: str,
    *,
    retry_delay_sec: float = RETRY_GIT_DELAY_SEC,
    max_retries: int = RETRY_GIT_MAX_RETRIES,
) -> None:
    """核对 MERGE_STAGE_1 清理结果：远端步骤分支、三个步骤工作树、本地步骤分支必须全部清空，任一不符判第 4 类停机。"""
    branch_name = f"step-{slug}"

    # 1. git ls-remote --heads origin step-<slug> 输出为空（瞬时网络失败按间隔重试 max_retries 次）
    eff_retries = max(0, int(max_retries))
    ls_rem: Optional[subprocess.CompletedProcess] = None
    last_ls_err = ""
    for attempt in range(1, eff_retries + 2):
        try:
            ls_rem = subprocess.run(
                ["git", "-C", str(repo_root), "ls-remote", "--heads", "origin", branch_name],
                env=build_subprocess_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=60,
            )
        except subprocess.TimeoutExpired:
            last_ls_err = "命令执行超时 (60s)"
            ls_rem = None
        else:
            if ls_rem.returncode == 0:
                break
            last_ls_err = ls_rem.stderr.strip() or ls_rem.stdout.strip() or f"exit={ls_rem.returncode}"
        if attempt < eff_retries + 1 and retry_delay_sec > 0:
            time.sleep(retry_delay_sec)

    if ls_rem is None or ls_rem.returncode != 0:
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_LS_REMOTE_FAILED",
            f"核对远端分支清理失败 (git ls-remote 重试 {eff_retries} 次后仍失败): {last_ls_err}",
        )
    if ls_rem.stdout.strip() != "":
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_REMOTE_BRANCH_REMAINS",
            f"清理后远端分支 origin/{branch_name} 仍存在: {ls_rem.stdout.strip()}",
        )

    # 2. git worktree list --porcelain 中不再含 step-<slug>、suite-<slug>、review-verify 三个工作树
    wt_res = subprocess.run(
        ["git", "-C", str(repo_root), "worktree", "list", "--porcelain"],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if wt_res.returncode != 0:
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_WORKTREE_LIST_FAILED",
            f"git worktree list --porcelain 执行失败: {wt_res.stderr.strip()}",
        )
    forbidden_wt_names = (branch_name, f"suite-{slug}", "review-verify")
    forbidden_realpaths = {os.path.realpath(worktrees_dir / name): name for name in forbidden_wt_names}
    remaining_wts: List[str] = []
    for raw_ln in wt_res.stdout.splitlines():
        if raw_ln.startswith("worktree "):
            wt_p = raw_ln[len("worktree "):].strip()
            rp = os.path.realpath(wt_p)
            if rp in forbidden_realpaths:
                remaining_wts.append(forbidden_realpaths[rp])
    for name in forbidden_wt_names:
        if (worktrees_dir / name).exists() and name not in remaining_wts:
            remaining_wts.append(name)
    if remaining_wts:
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_WORKTREE_REMAINS",
            f"清理后步骤相关工作树仍残留: {remaining_wts}",
        )

    # 3. git branch --list step-<slug> 输出为空
    br_res = subprocess.run(
        ["git", "-C", str(repo_root), "branch", "--list", branch_name],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if br_res.returncode != 0:
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_BRANCH_LIST_FAILED",
            f"git branch --list {branch_name} 执行失败: {br_res.stderr.strip()}",
        )
    if br_res.stdout.strip() != "":
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_LOCAL_BRANCH_REMAINS",
            f"清理后本地分支 {branch_name} 仍存在: {br_res.stdout.strip()}",
        )


def run_merge_stage_1(
    cfg: PipelineConfig,
    *,
    step_id: str,
    base_main_sha: str,
    suite_sha: str,
    verified_sha: str,
    allow_paths: Sequence[str],
    step_dir: pathlib.Path,
    capture_db: bool = True,
) -> Tuple[str, Optional[Dict[str, Any]]]:
    """8① MERGE_STAGE_1：核对 verified_sha == suite_sha == origin/step-<slug>，快进合入 main 并推送清理。"""
    slug = step_slug(step_id)
    branch_name = f"step-{slug}"
    log_lines: List[str] = []

    verify_main_anchored(
        cfg.repo_root,
        base_main_sha,
        do_fetch=True,
        retry_delay_sec=cfg.retry_git_delay_sec,
        max_retries=cfg.retry_git_max_retries,
    )

    if not suite_sha or not verified_sha or verified_sha != suite_sha:
        raise PipelineHaltError(
            4,
            "MERGE_SUITE_VERIFIED_SHA_MISMATCH",
            f"合入前提不成立: verified_sha={verified_sha!r} != suite_sha={suite_sha!r}",
        )

    rem_step = subprocess.run(
        ["git", "-C", str(cfg.repo_root), "rev-parse", f"refs/remotes/origin/{branch_name}"],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if rem_step.returncode != 0:
        raise PipelineHaltError(4, "MERGE_REMOTE_STEP_MISSING", rem_step.stderr.strip())
    remote_step_sha = rem_step.stdout.strip()
    if remote_step_sha != verified_sha:
        raise PipelineHaltError(
            4,
            "MERGE_REMOTE_STEP_MOVED",
            f"origin/{branch_name} ({remote_step_sha}) 与已核验提交 ({verified_sha}) 不一致",
        )

    check_protected_paths(cfg.repo_root, base_main_sha, verified_sha, allow_paths=allow_paths)

    pre_restart_db: Optional[Dict[str, Any]] = None
    if capture_db:
        pre_restart_db = capture_db_snapshot(cfg)
        (step_dir / "08-pre-restart-db.json").write_text(
            json.dumps(pre_restart_db, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )

    # 快进合入
    ff_res = subprocess.run(
        ["git", "-C", str(cfg.repo_root), "merge", "--ff-only", f"refs/remotes/origin/{branch_name}"],
        env=build_subprocess_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    log_lines.append(f"$ git merge --ff-only origin/{branch_name}\n{ff_res.stdout.strip()}")
    if ff_res.returncode != 0:
        raise PipelineHaltError(4, "MERGE_NOT_FAST_FORWARD", f"快进合入失败: {ff_res.stdout.strip()}")

    # 推送 main（瞬时网络失败最多重试 cfg.retry_git_max_retries 次）
    eff_retries = max(0, int(cfg.retry_git_max_retries))
    total_push_attempts = 1 + eff_retries
    pushed = False
    last_push_err = ""
    for attempt in range(1, total_push_attempts + 1):
        try:
            p_res = subprocess.run(
                ["git", "-C", str(cfg.repo_root), "push", "origin", "main"],
                env=build_subprocess_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=60,
            )
        except subprocess.TimeoutExpired:
            last_push_err = "命令执行超时 (60s)"
            log_lines.append(f"$ git push origin main (attempt {attempt}/{total_push_attempts})\nTIMEOUT (60s)")
        else:
            log_lines.append(
                f"$ git push origin main (attempt {attempt}/{total_push_attempts})\n{p_res.stdout.strip()}"
            )
            if p_res.returncode == 0:
                pushed = True
                break
            last_push_err = p_res.stdout.strip() or f"exit={p_res.returncode}"
        if attempt < total_push_attempts and cfg.retry_git_delay_sec > 0:
            time.sleep(cfg.retry_git_delay_sec)
    if not pushed:
        raise PipelineHaltError(
            5,
            "PUSH_MAIN_FAILED",
            f"推送 main 重试 {eff_retries} 次（间隔 {cfg.retry_git_delay_sec:g}s）后仍失败: {last_push_err}",
        )

    git_fetch_origin(
        cfg.repo_root,
        retry_delay_sec=cfg.retry_git_delay_sec,
        max_retries=cfg.retry_git_max_retries,
    )
    loc_m = subprocess.check_output(["git", "-C", str(cfg.repo_root), "rev-parse", "main"], text=True).strip()
    rem_m = subprocess.check_output(["git", "-C", str(cfg.repo_root), "rev-parse", "origin/main"], text=True).strip()
    if loc_m != verified_sha or rem_m != verified_sha:
        raise PipelineHaltError(
            4,
            "POST_PUSH_MAIN_MISMATCH",
            f"推送后 main/origin/main 与 verified_sha 不一致: main={loc_m}, origin/main={rem_m}, expected={verified_sha}",
        )

    # 删除远端分支、三个步骤相关工作树和本地分支，并逐项核对返回码与清理结果
    step_dir.mkdir(parents=True, exist_ok=True)
    del_rem_rc = 1
    del_rem_out = ""
    had_prior_del_attempt = False
    for attempt in range(1, total_push_attempts + 1):
        try:
            del_rem = subprocess.run(
                ["git", "-C", str(cfg.repo_root), "push", "origin", "--delete", branch_name],
                env=build_subprocess_env(),
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                timeout=60,
            )
        except subprocess.TimeoutExpired:
            del_rem_rc = 124
            del_rem_out = "命令执行超时 (60s)"
            had_prior_del_attempt = True
            log_lines.append(
                f"$ git push origin --delete {branch_name} (attempt {attempt}/{total_push_attempts}, TIMEOUT)"
            )
        else:
            del_rem_rc = del_rem.returncode
            del_rem_out = del_rem.stdout.strip()
            log_lines.append(
                f"$ git push origin --delete {branch_name} (attempt {attempt}/{total_push_attempts}, rc={del_rem_rc})\n{del_rem_out}"
            )
            if del_rem_rc == 0:
                break
            if "remote ref does not exist" in del_rem_out:
                if had_prior_del_attempt:
                    # 前一次尝试在服务端已删掉分支但回包中断，后续 verify_merge_stage1_cleanup 还会二次 ls-remote 确认
                    del_rem_rc = 0
                break
            had_prior_del_attempt = True
        if attempt < total_push_attempts and cfg.retry_git_delay_sec > 0:
            time.sleep(cfg.retry_git_delay_sec)

    for wt_name in (branch_name, f"suite-{slug}", "review-verify"):
        remove_worktree_if_exists(cfg.repo_root, cfg.worktrees_dir / wt_name, force=True)

    loc_exists = subprocess.run(
        ["git", "-C", str(cfg.repo_root), "show-ref", "--verify", "--quiet", f"refs/heads/{branch_name}"],
        env=build_subprocess_env(),
    ).returncode == 0
    del_loc_rc = 0
    del_loc_out = ""
    if loc_exists:
        del_loc = subprocess.run(
            ["git", "-C", str(cfg.repo_root), "branch", "-d", branch_name],
            env=build_subprocess_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        del_loc_rc = del_loc.returncode
        del_loc_out = del_loc.stdout.strip()
        log_lines.append(f"$ git branch -d {branch_name} (rc={del_loc_rc})\n{del_loc_out}")

    (step_dir / "08-merge-stage1.log").write_text("\n\n".join(log_lines) + "\n", encoding="utf-8")

    if del_rem_rc != 0:
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_REMOTE_DELETE_FAILED",
            f"删除远端分支 origin/{branch_name} 失败 (rc={del_rem_rc}): {del_rem_out}",
        )
    if del_loc_rc != 0:
        raise PipelineHaltError(
            4,
            "MERGE_CLEANUP_LOCAL_DELETE_FAILED",
            f"删除本地分支 {branch_name} 失败 (rc={del_loc_rc}): {del_loc_out}",
        )

    verify_merge_stage1_cleanup(
        cfg.repo_root,
        cfg.worktrees_dir,
        slug,
        retry_delay_sec=cfg.retry_git_delay_sec,
        max_retries=cfg.retry_git_max_retries,
    )
    return verified_sha, pre_restart_db


def run_merge_stage_2(
    cfg: PipelineConfig,
    *,
    pre_8080_pid: Optional[int],
    step_dir: pathlib.Path,
) -> int:
    """8② MERGE_STAGE_2：以 start_new_session=True 执行 ./bin/restart.sh 并核对唯一新 Java 进程（进程号必须更新）。"""
    if not isinstance(pre_8080_pid, int) or isinstance(pre_8080_pid, bool) or pre_8080_pid <= 0:
        raise PipelineHaltError(
            7,
            "MERGE_STAGE2_MISSING_PRE_RESTART_PID",
            f"MERGE_STAGE_2 缺少重启前 8080 进程号 pre_restart_pid ({pre_8080_pid!r})，拒绝跳过进程更新核对",
        )
    new_pid, restart_log = restart_service_new_session(cfg, pre_pid=pre_8080_pid)
    (step_dir / "08-merge-stage2.log").write_text(
        f"pre_pid={pre_8080_pid}\nnew_pid={new_pid}\n\n{restart_log}\n",
        encoding="utf-8",
    )
    return new_pid


def run_merge_stage_3(
    cfg: PipelineConfig,
    *,
    step_id: str,
    req_code: Optional[str],
    base_main_sha: str,
    verified_sha: str,
    pre_restart_db: Dict[str, Any],
    has_new_migrations: bool,
    declared_db_delta: Optional[Dict[str, Any]],
    step_dir: pathlib.Path,
    casecheck_cmd: Optional[List[str]] = None,
    registered_groups_override: Optional[Sequence[str]] = None,
    api_base_override: Optional[str] = None,
    skip_live_db_and_ticket: bool = False,
) -> Dict[str, Any]:
    """8③ MERGE_STAGE_3：脚本双口径推导预期值（全仓 casecheck 总数 + Java 已注册用例总数），执行正式库与验证台只读核对，最后回写需求单 COMPLETED。"""
    # 1. 在合入后的 main 上推导全仓 casecheck 总用例数、当前 Java 已注册用例总数与最新 Flyway V 号（R3、DEC-20261217-01）
    cc_cmd = casecheck_cmd or list(CASECHECK_CMD)
    r_cc = subprocess.run(
        cc_cmd,
        cwd=str(cfg.repo_root),
        env=_build_maven_env(),
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=300,
    )
    if r_cc.returncode != 0:
        raise PipelineHaltError(4, "MERGE_MAIN_CASECHECK_FAILED", f"合入后 main 上 casecheck 失败: {r_cc.stdout[-500:]}")
    try:
        derived_casecheck_total = parse_casecheck_total_cases(r_cc.stdout)
    except ValueError as exc:
        raise PipelineHaltError(4, "MERGE_CASECHECK_PARSE_FAILED", str(exc)) from exc

    derived_registered_total, registered_groups = derive_registered_workbench_cases(
        cfg.repo_root,
        registered_groups_override=registered_groups_override,
    )
    if derived_registered_total <= 0 or derived_registered_total > derived_casecheck_total:
        raise PipelineHaltError(
            4,
            "MERGE_REGISTERED_EXCEEDS_CASECHECK",
            f"Java 已注册用例数 ({derived_registered_total}) 超出合法范围 (1..{derived_casecheck_total}，casecheck 全仓总数={derived_casecheck_total})",
        )

    derived_flyway_ver = derive_latest_flyway_version(cfg.repo_root)

    # 2. 核对重启后的正式库（COUNT(*) + CHECKSUM TABLE + Flyway 最后版本）
    post_restart_db = pre_restart_db
    if not skip_live_db_and_ticket:
        post_restart_db = capture_db_snapshot(cfg)
        verify_post_restart_db_snapshot(
            pre_restart_db,
            post_restart_db,
            derived_flyway_version=derived_flyway_ver,
            has_new_migrations=has_new_migrations,
            declared_db_delta=declared_db_delta,
        )

    # 3. 固定只读接口：GET /api/health 与 GET /api/workbench/tree（核对 Java 已注册用例总数）
    effective_api_base = api_base_override or cfg.api_base
    st_h, health_obj, _ = http_json_request(f"{effective_api_base}/api/health", timeout_sec=15.0)
    if st_h != 200:
        raise PipelineHaltError(4, "MERGE_HEALTH_NOT_200", f"GET /api/health 状态码为 {st_h}")

    st_t, tree_obj, _ = http_json_request(f"{effective_api_base}/api/workbench/tree", timeout_sec=30.0)
    if st_t != 200 or not isinstance(tree_obj, dict) or not isinstance(tree_obj.get("root"), dict):
        raise PipelineHaltError(4, "MERGE_WORKBENCH_TREE_INVALID", f"GET /api/workbench/tree 响应异常: status={st_t}")
    tree_total = tree_obj["root"].get("totalCases")
    if tree_total != derived_registered_total:
        raise PipelineHaltError(
            4,
            "MERGE_TREE_CASES_MISMATCH",
            f"验证台根节点用例数 ({tree_total}) 与脚本在 main 上推导的 Java 已注册用例总数 ({derived_registered_total}) 不一致 "
            f"(casecheck 全仓总数={derived_casecheck_total})",
        )

    # 4. 运行验证台根节点（唯一 POST，在临时 H2 中运行）
    st_r, run_obj, _ = http_json_request(
        f"{effective_api_base}/api/workbench/run",
        method="POST",
        payload={"nodeId": "root"},
        timeout_sec=180.0,
    )
    if st_r != 200 or not isinstance(run_obj, dict):
        raise PipelineHaltError(4, "MERGE_WORKBENCH_RUN_FAILED", f"POST /api/workbench/run 异常: status={st_r}")
    if (
        run_obj.get("failedCases") != 0
        or run_obj.get("totalCases") != derived_registered_total
        or run_obj.get("passedCases") != derived_registered_total
    ):
        raise PipelineHaltError(
            4,
            "MERGE_WORKBENCH_CASES_FAILED",
            f"验证台根节点运行不达标: total={run_obj.get('totalCases')}, "
            f"passed={run_obj.get('passedCases')}, failed={run_obj.get('failedCases')}, "
            f"expected_registered={derived_registered_total} (casecheck_all={derived_casecheck_total})",
        )

    # 5. 运行后再次核对正式库整库快照，必须与运行前完全一致
    if not skip_live_db_and_ticket:
        post_wb_db = capture_db_snapshot(cfg)
        verify_db_snapshot_unchanged(post_restart_db, post_wb_db, label="MERGE_STAGE_3 验证台运行后")
        verify_no_temp_check_databases(cfg, label="MERGE_STAGE_3 结束")

    # 6. 上述全部只读核对完成后，由脚本回写本步需求单 COMPLETED（R1）
    req_completion = None
    if req_code and not skip_live_db_and_ticket:
        req_completion = complete_step_requirement_ticket(
            cfg,
            req_code=req_code,
            step_id=step_id,
            base_main_sha=base_main_sha,
            merged_sha=verified_sha,
        )

    step_dir.mkdir(parents=True, exist_ok=True)
    result = {
        "step_id": step_id,
        "verified_sha": verified_sha,
        "derived_total_cases": derived_casecheck_total,
        "derived_casecheck_total_cases": derived_casecheck_total,
        "derived_registered_total_cases": derived_registered_total,
        "registered_case_group_count": len(registered_groups),
        "derived_flyway_version": derived_flyway_ver,
        "health": health_obj,
        "workbench_tree_total_cases": tree_total,
        "workbench_run": {
            "totalCases": run_obj.get("totalCases"),
            "passedCases": run_obj.get("passedCases"),
            "failedCases": run_obj.get("failedCases"),
        },
        "db_unchanged_after_workbench": True,
        "requirement_completed": req_completion,
    }
    (step_dir / "08-merge-stage3.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return result
