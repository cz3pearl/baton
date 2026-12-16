#!/usr/bin/env python3
"""agy -p 无头子进程执行器、进程组硬超时销毁、JSON 信封与标准库 Schema 白名单校验器。"""

from __future__ import annotations

from dataclasses import dataclass
import datetime
import json
import os
import pathlib
import signal
import subprocess
import time
from typing import Any, Callable, Dict, List, Optional

from .config import (
    EFFORT_LEVEL,
    PipelineConfig,
    PipelineHaltError,
    VALID_PROMPT_VERDICTS,
    VALID_REVIEW_VERDICTS,
    VALID_SEVERITIES,
    build_subprocess_env,
)


@dataclass
class AgyCallResult:
    attempt: int
    exit_code: int
    duration_seconds: float
    conversation_id: str
    status: str
    response: str
    structured_output: Optional[Dict[str, Any]]
    envelope: Dict[str, Any]
    out_path: pathlib.Path
    err_path: pathlib.Path
    meta_path: pathlib.Path


def validate_against_schema(data: Any, schema: Dict[str, Any], path: str = "$") -> None:
    """R9、R17：标准库 JSON Schema 子集白名单校验器（未知键、缺键、未知枚举、类型不符一律判停）。"""
    if not isinstance(schema, dict):
        raise PipelineHaltError(7, "SCHEMA_DEFINITION_INVALID", f"{path}: Schema 定义不是对象")

    if "anyOf" in schema:
        branches = schema["anyOf"]
        if not isinstance(branches, list) or not branches:
            raise PipelineHaltError(7, "SCHEMA_DEFINITION_INVALID", f"{path}: anyOf 非法")
        last_err: Optional[PipelineHaltError] = None
        for br in branches:
            try:
                validate_against_schema(data, br, path)
                return
            except PipelineHaltError as err:
                last_err = err
        raise PipelineHaltError(
            7,
            "SCHEMA_VALIDATION_FAILED",
            f"{path}: 不满足 anyOf 任一分支 ({last_err.detail if last_err else 'unknown'})",
        )

    expected_type = schema.get("type")
    if isinstance(expected_type, list):
        matched = False
        for t in expected_type:
            if _check_primitive_type(data, t):
                matched = True
                expected_type = t
                break
        if not matched:
            raise PipelineHaltError(
                7,
                "SCHEMA_TYPE_MISMATCH",
                f"{path}: 期望类型 {schema.get('type')}，实际为 {type(data).__name__}",
            )
    elif isinstance(expected_type, str):
        if not _check_primitive_type(data, expected_type):
            raise PipelineHaltError(
                7,
                "SCHEMA_TYPE_MISMATCH",
                f"{path}: 期望类型 {expected_type}，实际为 {type(data).__name__}",
            )
    else:
        raise PipelineHaltError(7, "SCHEMA_MISSING_TYPE", f"{path}: Schema 缺少明确的 type 白名单")

    if "enum" in schema:
        allowed_vals = schema["enum"]
        if data not in allowed_vals:
            raise PipelineHaltError(
                7,
                "SCHEMA_ENUM_UNKNOWN",
                f"{path}: 值 {data!r} 不在白名单枚举 {allowed_vals} 中",
            )

    if expected_type == "string":
        min_len = schema.get("minLength", 0)
        if len(data) < min_len:
            raise PipelineHaltError(
                7,
                "SCHEMA_STRING_TOO_SHORT",
                f"{path}: 字符串长度 {len(data)} 小于 minLength={min_len}",
            )
    elif expected_type == "integer":
        if "minimum" in schema and data < schema["minimum"]:
            raise PipelineHaltError(
                7,
                "SCHEMA_INTEGER_TOO_SMALL",
                f"{path}: 整数 {data} 小于 minimum={schema['minimum']}",
            )
    elif expected_type == "array":
        min_items = schema.get("minItems", 0)
        if len(data) < min_items:
            raise PipelineHaltError(
                7,
                "SCHEMA_ARRAY_TOO_SHORT",
                f"{path}: 数组长度 {len(data)} 小于 minItems={min_items}",
            )
        item_schema = schema.get("items")
        if item_schema is not None:
            for idx, item in enumerate(data):
                validate_against_schema(item, item_schema, f"{path}[{idx}]")
    elif expected_type == "object":
        required_keys = schema.get("required", [])
        for req_k in required_keys:
            if req_k not in data:
                raise PipelineHaltError(
                    7,
                    "SCHEMA_REQUIRED_KEY_MISSING",
                    f"{path}: 缺少必填键 {req_k!r}",
                )
        props = schema.get("properties", {})
        add_props = schema.get("additionalProperties", False)
        for k, v in data.items():
            if k in props:
                validate_against_schema(v, props[k], f"{path}.{k}")
            else:
                if add_props is False:
                    raise PipelineHaltError(
                        7,
                        "SCHEMA_UNKNOWN_KEY",
                        f"{path}: 出现未列入白名单的多余键 {k!r}",
                    )
                elif isinstance(add_props, dict):
                    validate_against_schema(v, add_props, f"{path}.{k}")
                else:
                    raise PipelineHaltError(
                        7,
                        "SCHEMA_WILDCARD_FORBIDDEN",
                        f"{path}: R17 禁止无约束 additionalProperties=true，未知键 {k!r}",
                    )


def _check_primitive_type(val: Any, type_name: str) -> bool:
    if type_name == "null":
        return val is None
    if type_name == "boolean":
        return isinstance(val, bool)
    if type_name == "integer":
        return isinstance(val, int) and not isinstance(val, bool)
    if type_name == "string":
        return isinstance(val, str)
    if type_name == "array":
        return isinstance(val, list)
    if type_name == "object":
        return isinstance(val, dict)
    return False


def validate_structured_semantics(
    structured: Dict[str, Any],
    phase: str,
    has_new_migrations: bool = False,
) -> None:
    """R9、R12、R3、R1、R6：在 JSON Schema 之上校验结论的业务自洽性与白名单规则。"""
    allowed_phases = {"GEN_PLAN_PROMPT", "REVIEW_PLAN", "GEN_IMPL_PROMPT", "VERIFY_IMPL"}
    if phase not in allowed_phases:
        raise PipelineHaltError(7, "UNKNOWN_STRUCTURED_PHASE", f"未知的结构化结论阶段: {phase!r}")

    if not isinstance(structured, dict):
        raise PipelineHaltError(7, "STRUCTURED_NOT_OBJECT", "structured_output 不是 JSON 对象")

    if phase == "GEN_PLAN_PROMPT":
        verdict = structured.get("verdict")
        if verdict not in VALID_PROMPT_VERDICTS:
            raise PipelineHaltError(7, "UNKNOWN_PROMPT_VERDICT", f"未知 verdict: {verdict!r}")
        if verdict == "READY":
            if structured.get("needs_spec_change") or structured.get("needs_product_decision"):
                raise PipelineHaltError(
                    7,
                    "VERDICT_CONTRADICTION",
                    "GEN_PLAN_PROMPT verdict=READY 时 needs_spec_change 与 needs_product_decision 必须为 false",
                )
            txt = structured.get("plan_prompt_markdown", "")
            if not isinstance(txt, str) or not txt.strip():
                raise PipelineHaltError(7, "EMPTY_PLAN_PROMPT", "GEN_PLAN_PROMPT 的 plan_prompt_markdown 为空")
            _assert_prompt_no_forbidden_ops(txt, "GEN_PLAN_PROMPT")
        return

    if phase == "GEN_IMPL_PROMPT":
        verdict = structured.get("verdict")
        if verdict not in VALID_PROMPT_VERDICTS:
            raise PipelineHaltError(7, "UNKNOWN_PROMPT_VERDICT", f"未知 verdict: {verdict!r}")
        if verdict == "READY":
            if structured.get("needs_spec_change") or structured.get("needs_product_decision"):
                raise PipelineHaltError(
                    7,
                    "VERDICT_CONTRADICTION",
                    "GEN_IMPL_PROMPT verdict=READY 时 needs_spec_change 与 needs_product_decision 必须为 false",
                )
            subgoals = structured.get("subgoals")
            if not isinstance(subgoals, list) or not subgoals:
                raise PipelineHaltError(7, "EMPTY_SUBGOALS", "GEN_IMPL_PROMPT verdict=READY 时 subgoals 不能为空")
            for idx, sg in enumerate(subgoals):
                pm = sg.get("prompt_markdown", "")
                if not isinstance(pm, str) or not pm.strip():
                    raise PipelineHaltError(7, "EMPTY_SUBGOAL_PROMPT", f"子目标 {idx} prompt_markdown 为空")
                _assert_prompt_no_forbidden_ops(pm, f"GEN_IMPL_PROMPT.subgoals[{idx}]")
        return

    # REVIEW_PLAN 或 VERIFY_IMPL
    verdict = structured.get("verdict")
    if verdict not in VALID_REVIEW_VERDICTS:
        raise PipelineHaltError(7, "UNKNOWN_REVIEW_VERDICT", f"未知审查 verdict: {verdict!r}")

    findings = structured.get("findings")
    if not isinstance(findings, list):
        raise PipelineHaltError(7, "FINDINGS_NOT_LIST", "findings 必须是数组")

    blocking_count = 0
    for idx, f_item in enumerate(findings):
        if not isinstance(f_item, dict):
            raise PipelineHaltError(7, "FINDING_NOT_OBJECT", f"findings[{idx}] 不是对象")
        sev = f_item.get("severity")
        if sev not in VALID_SEVERITIES:
            raise PipelineHaltError(7, "UNKNOWN_FINDING_SEVERITY", f"findings[{idx}].severity 非法: {sev!r}")
        if sev == "BLOCKING":
            blocking_count += 1

    needs_spec = bool(structured.get("needs_spec_change"))
    needs_prod = bool(structured.get("needs_product_decision"))

    # R9 & R12：不粉饰太平，拦截自相矛盾结论
    if verdict == "PASS":
        if blocking_count > 0:
            raise PipelineHaltError(
                7,
                "VERDICT_CONTRADICTION",
                f"{phase} 自相矛盾：verdict=PASS 却包含 {blocking_count} 条 BLOCKING 发现",
            )
        if needs_spec or needs_prod:
            raise PipelineHaltError(
                7,
                "VERDICT_CONTRADICTION",
                f"{phase} 自相矛盾：verdict=PASS 但 needs_spec_change={needs_spec}, needs_product_decision={needs_prod}",
            )
        if phase == "VERIFY_IMPL" and has_new_migrations:
            delta = structured.get("declared_db_delta")
            if not isinstance(delta, dict) or not isinstance(delta.get("table_counts"), dict):
                raise PipelineHaltError(
                    7,
                    "MISSING_DECLARED_DB_DELTA",
                    "本步新增了 Flyway 迁移文件，但 VERIFY_IMPL(PASS) 未提供合法的 declared_db_delta",
                )
    elif verdict == "REVISE":
        if needs_spec or needs_prod:
            raise PipelineHaltError(
                7,
                "VERDICT_CONTRADICTION",
                f"{phase} 自相矛盾：needs_spec_change 或 needs_product_decision 为 true 时必须判 ESCALATE_USER 而非 REVISE",
            )
        if blocking_count == 0:
            raise PipelineHaltError(
                7,
                "VERDICT_CONTRADICTION",
                f"{phase} 自相矛盾：verdict=REVISE 却没有任何 BLOCKING 发现",
            )
        if phase == "VERIFY_IMPL":
            fix_sgs = structured.get("fix_subgoals")
            if not isinstance(fix_sgs, list) or not fix_sgs:
                raise PipelineHaltError(
                    7,
                    "VERDICT_CONTRADICTION",
                    "VERIFY_IMPL verdict=REVISE 时 fix_subgoals 必须为非空数组",
                )
            for idx, sg in enumerate(fix_sgs):
                _assert_prompt_no_forbidden_ops(sg.get("prompt_markdown", ""), f"VERIFY_IMPL.fix_subgoals[{idx}]")


def _assert_prompt_no_forbidden_ops(prompt_md: str, label: str) -> None:
    """R1、R6：生成的提示词不得指示实施者调用 req-cli.py 或启停 restart.sh。"""
    lowered = prompt_md.lower()
    for token, code in (
        ("req-cli.py create", "PROMPT_CONTAINS_REQ_CLI"),
        ("req-cli.py update", "PROMPT_CONTAINS_REQ_CLI"),
        ("bin/restart.sh", "PROMPT_CONTAINS_RESTART_SH"),
        ("bin/start.sh", "PROMPT_CONTAINS_START_SH"),
        ("bin/stop.sh", "PROMPT_CONTAINS_STOP_SH"),
    ):
        if token in lowered:
            raise PipelineHaltError(
                7,
                code,
                f"{label} 生成的提示词违反 R1/R6，包含了禁止让模型执行的指令 {token!r}",
            )


def _terminate_process_group(proc: subprocess.Popen) -> None:
    """按进程组销毁超时子进程及其派生进程树。"""
    try:
        pgid = os.getpgid(proc.pid)
    except (ProcessLookupError, PermissionError):
        pgid = proc.pid
    try:
        os.killpg(pgid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError):
        try:
            proc.terminate()
        except ProcessLookupError:
            pass
    try:
        proc.wait(timeout=1.0)
    except subprocess.TimeoutExpired:
        pass
    try:
        os.killpg(pgid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        try:
            proc.kill()
        except ProcessLookupError:
            pass
    try:
        proc.wait(timeout=2.0)
    except subprocess.TimeoutExpired:
        pass


class _CallAttemptFailure(Exception):
    def __init__(self, reason: str, exit_code: int, timed_out: bool = False):
        super().__init__(reason)
        self.reason = reason
        self.exit_code = exit_code
        self.timed_out = timed_out


class AgyRunner:
    """封装 agy -p 调用、进程组硬超时、落盘记录、单次安全重试与双重 Schema 校验。"""

    def __init__(self, cfg: PipelineConfig):
        self.cfg = cfg

    def run(
        self,
        *,
        prompt_text: str,
        model: str,
        cwd: pathlib.Path,
        artifact_prefix: pathlib.Path,
        timeout_sec: int,
        schema_path: Optional[pathlib.Path] = None,
        can_retry_fn: Optional[Callable[[], bool]] = None,
        prepare_retry_fn: Optional[Callable[[], None]] = None,
    ) -> AgyCallResult:
        artifact_prefix.parent.mkdir(parents=True, exist_ok=True)
        in_path = artifact_prefix.parent / f"{artifact_prefix.name}.in.md"
        in_path.write_text(prompt_text, encoding="utf-8")

        loaded_schema: Optional[Dict[str, Any]] = None
        if schema_path is not None:
            if not schema_path.is_file():
                raise PipelineHaltError(7, "SCHEMA_FILE_MISSING", f"Schema 文件不存在: {schema_path}")
            loaded_schema = json.loads(schema_path.read_text(encoding="utf-8"))

        settings_path = self.cfg.settings_template_path
        if not settings_path.is_file():
            raise PipelineHaltError(7, "SETTINGS_FILE_MISSING", f"会话权限模板不存在: {settings_path}")

        cmd: List[str] = [
            self.cfg.agy_bin,
            "-p",
            prompt_text,
            "--model",
            model,
            "--effort",
            EFFORT_LEVEL,
            "--output-format",
            "json",
            "--print-timeout",
            f"{timeout_sec}s",
            "--disable-slash-commands",
            "--settings",
            str(settings_path),
        ]
        if schema_path is not None:
            cmd.extend(["--json-schema", str(schema_path)])

        last_failure: Optional[_CallAttemptFailure] = None
        for attempt in (1, 2):
            if attempt == 2:
                if can_retry_fn is not None and not can_retry_fn():
                    raise PipelineHaltError(
                        7,
                        "DIRTY_STATE_NO_RETRY",
                        f"第 1 次调用失败（{last_failure.reason if last_failure else ''}）且现场不再满足安全重试条件，拒绝盲目重跑",
                    )
                if prepare_retry_fn is not None:
                    prepare_retry_fn()
                if self.cfg.retry_model_delay_sec > 0:
                    time.sleep(self.cfg.retry_model_delay_sec)

            try:
                envelope, rc, elapsed, out_path, err_path, meta_path = self._run_single_attempt(
                    cmd=cmd,
                    cwd=cwd,
                    artifact_prefix=artifact_prefix,
                    attempt=attempt,
                    timeout_sec=timeout_sec,
                )
            except _CallAttemptFailure as fail:
                last_failure = fail
                if attempt == 1:
                    continue
                raise PipelineHaltError(
                    5,
                    "AGY_CALL_FAILED_AFTER_RETRY",
                    f"agy 调用重试 1 次后仍失败 (exit={fail.exit_code}): {fail.reason}",
                ) from fail

            # 调用返回了合法 JSON 且 status == SUCCESS；接下来做 Schema 白名单校验（Schema 不合规属第 7 类，不盲目重试）
            structured: Optional[Dict[str, Any]] = None
            if loaded_schema is not None:
                if "structured_output" not in envelope or envelope["structured_output"] is None:
                    raise PipelineHaltError(
                        7,
                        "MISSING_STRUCTURED_OUTPUT",
                        f"{artifact_prefix.name}: 传入了 --json-schema 但返回信封缺少 structured_output",
                    )
                raw_so = envelope["structured_output"]
                validate_against_schema(raw_so, loaded_schema)
                structured = raw_so

            conv_id = str(envelope.get("conversation_id") or "")
            resp_text = envelope.get("response")
            if not isinstance(resp_text, str):
                raise PipelineHaltError(7, "ENVELOPE_RESPONSE_INVALID", "agy 返回信封的 response 不是字符串")

            return AgyCallResult(
                attempt=attempt,
                exit_code=rc,
                duration_seconds=elapsed,
                conversation_id=conv_id,
                status="SUCCESS",
                response=resp_text,
                structured_output=structured,
                envelope=envelope,
                out_path=out_path,
                err_path=err_path,
                meta_path=meta_path,
            )

        raise PipelineHaltError(
            5,
            "AGY_CALL_FAILED",
            f"agy 调用失败: {last_failure.reason if last_failure else 'unknown'}",
        )

    def _run_single_attempt(
        self,
        *,
        cmd: List[str],
        cwd: pathlib.Path,
        artifact_prefix: pathlib.Path,
        attempt: int,
        timeout_sec: int,
    ):
        out_path = artifact_prefix.parent / f"{artifact_prefix.name}.out.json"
        err_path = artifact_prefix.parent / f"{artifact_prefix.name}.err.log"
        meta_path = artifact_prefix.parent / f"{artifact_prefix.name}.meta.json"
        if attempt == 2:
            # 保留第 1 次失败现场供排障
            att1_out = artifact_prefix.parent / f"{artifact_prefix.name}.attempt1.out.json"
            att1_err = artifact_prefix.parent / f"{artifact_prefix.name}.attempt1.err.log"
            att1_meta = artifact_prefix.parent / f"{artifact_prefix.name}.attempt1.meta.json"
            if out_path.exists():
                os.replace(out_path, att1_out)
            if err_path.exists():
                os.replace(err_path, att1_err)
            if meta_path.exists():
                os.replace(meta_path, att1_meta)

        hard_limit = timeout_sec + self.cfg.hard_timeout_grace_sec
        started_iso = datetime.datetime.now().isoformat(timespec="seconds")
        t0 = time.monotonic()
        timed_out = False
        rc = -1

        env = build_subprocess_env()
        with open(out_path, "wb") as out_f, open(err_path, "wb") as err_f:
            proc = subprocess.Popen(
                cmd,
                cwd=str(cwd),
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=out_f,
                stderr=err_f,
                start_new_session=True,
            )
            try:
                rc = proc.wait(timeout=hard_limit)
            except subprocess.TimeoutExpired:
                timed_out = True
                _terminate_process_group(proc)
                rc = -9

        elapsed = round(time.monotonic() - t0, 3)
        ended_iso = datetime.datetime.now().isoformat(timespec="seconds")
        cmd_redacted = list(cmd)
        if len(cmd_redacted) >= 3:
            cmd_redacted[2] = f"<prompt:{len(cmd[2])} chars>"
        meta = {
            "attempt": attempt,
            "started_at": started_iso,
            "ended_at": ended_iso,
            "duration_seconds": elapsed,
            "exit_code": rc,
            "timed_out": timed_out,
            "cwd": str(cwd),
            "cmd": cmd_redacted,
        }
        meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

        if timed_out:
            raise _CallAttemptFailure(f"超过外层硬超时 {hard_limit}s，已按进程组销毁", rc, timed_out=True)
        if rc == 3:
            raise _CallAttemptFailure("agy 退出码 3（--print-timeout 超时）", rc, timed_out=True)
        if rc != 0:
            err_preview = err_path.read_text(encoding="utf-8", errors="replace").strip().splitlines()
            tail = err_preview[-1] if err_preview else "<empty stderr>"
            raise _CallAttemptFailure(f"agy 非零退出码 {rc}: {tail}", rc)

        raw_out = out_path.read_text(encoding="utf-8", errors="replace").strip()
        if not raw_out:
            raise _CallAttemptFailure("agy stdout 为空", rc)
        try:
            envelope = json.loads(raw_out)
        except json.JSONDecodeError as exc:
            raise _CallAttemptFailure(f"agy stdout 不是合法 JSON: {exc}", rc) from exc

        if not isinstance(envelope, dict):
            raise _CallAttemptFailure("agy stdout JSON 顶层不是对象", rc)
        st = envelope.get("status")
        if st != "SUCCESS":
            err_msg = envelope.get("error") or f"status={st!r}"
            raise _CallAttemptFailure(f"agy 返回状态非 SUCCESS ({err_msg})", rc)

        return envelope, rc, elapsed, out_path, err_path, meta_path
