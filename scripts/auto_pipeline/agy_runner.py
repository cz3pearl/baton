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
    actual_model: str
    fallback_from: Optional[str] = None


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
    """R9、R12、R3：在 JSON Schema 之上校验结论的业务自洽性与白名单规则。"""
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
                pm = sg.get("prompt_markdown", "") if isinstance(sg, dict) else ""
                if not isinstance(pm, str) or not pm.strip():
                    raise PipelineHaltError(7, "EMPTY_SUBGOAL_PROMPT", f"子目标 {idx} prompt_markdown 为空")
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
                pm = sg.get("prompt_markdown", "") if isinstance(sg, dict) else ""
                if not isinstance(pm, str) or not pm.strip():
                    raise PipelineHaltError(7, "EMPTY_SUBGOAL_PROMPT", f"修正子目标 {idx} prompt_markdown 为空")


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
    def __init__(
        self,
        reason: str,
        exit_code: int,
        timed_out: bool = False,
        quota_exhausted: bool = False,
        transient_network: bool = False,
    ):
        super().__init__(reason)
        self.reason = reason
        self.exit_code = exit_code
        self.timed_out = timed_out
        self.quota_exhausted = quota_exhausted
        self.transient_network = transient_network


def _parse_agy_error_objects(raw_err: str) -> List[Dict[str, Any]]:
    """从 stderr 中安全提取全部合法的 `AGY_ERROR: {...}` JSON 对象行。"""
    objs: List[Dict[str, Any]] = []
    marker = "AGY_ERROR:"
    for raw_ln in raw_err.splitlines():
        ln = raw_ln.strip()
        if not ln:
            continue
        pos = ln.find(marker)
        if pos == -1:
            continue
        payload_txt = ln[pos + len(marker) :].strip()
        if not payload_txt.startswith("{"):
            continue
        try:
            parsed = json.loads(payload_txt)
        except json.JSONDecodeError:
            continue
        if isinstance(parsed, dict):
            objs.append(parsed)
    return objs


def _is_quota_exhausted_by_whitelist(
    envelope: Optional[Dict[str, Any]],
    agy_errors: List[Dict[str, Any]],
) -> bool:
    """R17 额度耗尽严格白名单判定：
    ① AGY_ERROR 中 status == "RESOURCE_EXHAUSTED"（或 error_code == 429）且 short_error（不分大小写）含 "third-party quota reached"、"third-party usage limit reached" 或 "quota"；
    ② out_path JSON 中 status == "ERROR" 且 error（不分大小写）含 "third-party quota reached"、"third-party usage limit reached"（或同时含 "resource_exhausted" 与 "quota"）。

    "third-party usage limit reached" 是 agy 1.6.1 在 Opus 5 小时用量上限时的报错说法（2026-12-20 运行 20261220-214440 实测），
    例如 "5-hour third-party usage limit reached. Switch to Gemini models or wait for your limit to reset."
    """
    for ae in agy_errors:
        ae_status = ae.get("status")
        ae_code = ae.get("error_code")
        is_429_or_res = (
            ae_status == "RESOURCE_EXHAUSTED"
            or (isinstance(ae_code, int) and not isinstance(ae_code, bool) and ae_code == 429)
        )
        short_err = ae.get("short_error")
        if is_429_or_res and isinstance(short_err, str):
            short_lower = short_err.lower()
            if (
                "third-party quota reached" in short_lower
                or "third-party usage limit reached" in short_lower
                or "quota" in short_lower
            ):
                return True

    if envelope is not None and envelope.get("status") == "ERROR":
        env_err = envelope.get("error")
        if isinstance(env_err, str):
            err_lower = env_err.lower()
            if (
                "third-party quota reached" in err_lower
                or "third-party usage limit reached" in err_lower
                or ("resource_exhausted" in err_lower and "quota" in err_lower)
            ):
                return True

    return False


_TRANSIENT_NETWORK_TOKENS = (
    ": eof",
    "unexpected eof",
    "there was a network issue connecting to the server",
    "connection reset by peer",
    "connection refused",
    "broken pipe",
    "dial tcp",
    "no such host",
    "temporary failure in name resolution",
    "network is unreachable",
    "tls handshake timeout",
    "i/o timeout",
    "client.timeout exceeded",
    "http2: client connection lost",
    "stream error: stream id",
    "server closed idle connection",
    "502 bad gateway",
    "503 service unavailable",
    "504 gateway timeout",
)

_NON_TRANSIENT_AGY_STATUSES = frozenset({
    "RESOURCE_EXHAUSTED",
    "UNAUTHENTICATED",
    "PERMISSION_DENIED",
    "INVALID_ARGUMENT",
    "DEADLINE_EXCEEDED",
})


def _is_transient_network_failure_by_whitelist(
    envelope: Optional[Dict[str, Any]],
    agy_errors: List[Dict[str, Any]],
    raw_err: str,
    *,
    timed_out: bool,
    quota_exhausted: bool,
) -> bool:
    """R17 瞬时网络/上游传输故障严格白名单判定（DEC-20261231-01）：
    仅命中明确网络传输中断或上游 5xx/UNAVAILABLE 可重试错误时返回 True（启用多级延迟退避重试）；
    打印超时（timed_out）、额度耗尽（quota_exhausted）、401/403 认证失败或未知错误均返回 False（保持常规单次重试）。
    """
    if timed_out or quota_exhausted:
        return False

    for ae in agy_errors:
        ae_status = ae.get("status")
        if ae_status in ("UNAVAILABLE", "ABORTED"):
            return True
        if ae.get("code_kind") == "http" and ae.get("error_code") in (500, 502, 503, 504):
            return True
        if ae.get("retryable") is True and ae_status not in _NON_TRANSIENT_AGY_STATUSES:
            return True

    candidate_texts: List[str] = []
    for ae in agy_errors:
        se = ae.get("short_error")
        if isinstance(se, str) and se.strip():
            candidate_texts.append(se.lower())
    if envelope is not None and envelope.get("status") == "ERROR":
        ee = envelope.get("error")
        if isinstance(ee, str) and ee.strip():
            candidate_texts.append(ee.lower())
    if raw_err.strip():
        candidate_texts.append(raw_err.lower())

    for txt in candidate_texts:
        if any(tok in txt for tok in _TRANSIENT_NETWORK_TOKENS):
            return True

    return False


def _has_explicit_non_timeout_error(
    envelope: Optional[Dict[str, Any]],
    agy_errors: List[Dict[str, Any]],
) -> bool:
    """检查 out_path JSON 或 AGY_ERROR JSON 是否已给出明确的非打印超时错误。"""
    for ae in agy_errors:
        if ae.get("reason") == "print_timeout" or ae.get("status") == "DEADLINE_EXCEEDED":
            continue
        ae_status = ae.get("status")
        ae_code = ae.get("error_code")
        short_err = ae.get("short_error")
        if isinstance(short_err, str) and "print timeout" in short_err.lower():
            continue
        if (
            (isinstance(ae_status, str) and bool(ae_status.strip()))
            or (isinstance(ae_code, int) and not isinstance(ae_code, bool))
            or (isinstance(short_err, str) and bool(short_err.strip()))
        ):
            return True

    if envelope is not None:
        fin_reason = envelope.get("finished_reason")
        env_err = envelope.get("error")
        env_err_lower = env_err.lower() if isinstance(env_err, str) else ""
        if fin_reason == "print_timeout" or "print timeout" in env_err_lower:
            return False
        if isinstance(fin_reason, str) and fin_reason.strip() not in ("", "print_timeout"):
            return True
        if envelope.get("status") == "ERROR" and bool(env_err_lower.strip()):
            return True

    return False


def _extract_failure_summary(
    envelope: Optional[Dict[str, Any]],
    agy_errors: List[Dict[str, Any]],
    err_lines: List[str],
) -> Optional[str]:
    """按优先级提取真实失败摘要：AGY_ERROR.short_error -> envelope['error'] -> stderr 末行。"""
    for ae in reversed(agy_errors):
        short_err = ae.get("short_error")
        if isinstance(short_err, str) and short_err.strip():
            return short_err.strip()
    if envelope is not None:
        env_err = envelope.get("error")
        if isinstance(env_err, str) and env_err.strip():
            return env_err.strip()
    if err_lines:
        return err_lines[-1]
    return None


class AgyRunner:
    """封装 agy -p 调用、进程组硬超时、落盘记录、单次安全重试、额度耗尽自动回退与双重 Schema 校验。"""

    def __init__(self, cfg: PipelineConfig):
        self.cfg = cfg
        self._quota_exhausted_models: set[str] = set()

    @staticmethod
    def _sleep_before_retry(delay_sec: float) -> None:
        time.sleep(delay_sec)

    @staticmethod
    def _archive_triplet_non_overwriting(
        artifact_prefix: pathlib.Path,
        src_stem: str,
        tag_base: str,
        sep_for_index: str = "",
    ) -> None:
        """将 `<src_stem>.{out.json,err.log,meta.json}` 不覆盖地改名归档为 `<prefix>.<tag_base>[N].*`。"""
        parent = artifact_prefix.parent
        base_name = artifact_prefix.name
        exts = (".out.json", ".err.log", ".meta.json")
        if not any((parent / f"{src_stem}{ext}").exists() for ext in exts):
            return

        idx = 1
        while True:
            tag = tag_base if idx == 1 else f"{tag_base}{sep_for_index}{idx}"
            if not any((parent / f"{base_name}.{tag}{ext}").exists() for ext in exts):
                break
            idx += 1

        for ext in exts:
            src = parent / f"{src_stem}{ext}"
            if src.exists():
                os.replace(src, parent / f"{base_name}.{tag}{ext}")

    def _archive_quota_primary_files(self, artifact_prefix: pathlib.Path, current_attempt: int) -> None:
        """主模型命中额度耗尽时，将其失败产物不覆盖地保存为 `<prefix>.quota-primary[N].{out.json,err.log,meta.json}`。"""
        base_name = artifact_prefix.name
        for prev_idx in range(1, current_attempt):
            self._archive_triplet_non_overwriting(artifact_prefix, f"{base_name}.attempt{prev_idx}", "quota-primary")
        self._archive_triplet_non_overwriting(artifact_prefix, base_name, "quota-primary")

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
        fallback_model: Optional[str] = None,
        on_retry_log_fn: Optional[Callable[[str], None]] = None,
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

        def _build_cmd(target_model: str) -> List[str]:
            c: List[str] = [
                self.cfg.agy_bin,
                "-p",
                prompt_text,
                "--model",
                target_model,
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
                c.extend(["--json-schema", str(schema_path)])
            return c

        has_fallback = bool(fallback_model and fallback_model != model)
        if has_fallback and model in self._quota_exhausted_models:
            active_model = fallback_model  # type: ignore[assignment]
            fallback_from: Optional[str] = model
        else:
            active_model = model
            fallback_from = None

        network_delays = tuple(float(d) for d in self.cfg.retry_model_network_delays_sec)

        while True:
            last_failure: Optional[_CallAttemptFailure] = None
            switched_to_fallback = False
            attempt = 1

            while True:
                try:
                    envelope, rc, elapsed, out_path, err_path, meta_path = self._run_single_attempt(
                        cmd=_build_cmd(active_model),
                        active_model=active_model,
                        cwd=cwd,
                        artifact_prefix=artifact_prefix,
                        attempt=attempt,
                        timeout_sec=timeout_sec,
                    )
                except _CallAttemptFailure as fail:
                    last_failure = fail
                    if fail.quota_exhausted and has_fallback and fallback_from is None:
                        if can_retry_fn is not None and not can_retry_fn():
                            raise PipelineHaltError(
                                7,
                                "DIRTY_STATE_NO_RETRY",
                                f"主模型 {active_model} 额度耗尽（{fail.reason}）且现场不再满足安全重试条件，拒绝回退重跑",
                            ) from fail
                        if prepare_retry_fn is not None:
                            prepare_retry_fn()
                        self._archive_quota_primary_files(artifact_prefix, current_attempt=attempt)
                        self._quota_exhausted_models.add(active_model)
                        fallback_from = active_model
                        active_model = fallback_model  # type: ignore[assignment]
                        switched_to_fallback = True
                        break

                    if fail.transient_network and len(network_delays) > 0:
                        allowed_retries = len(network_delays)
                        delay_sec = network_delays[attempt - 1] if (attempt - 1) < len(network_delays) else 0.0
                    else:
                        allowed_retries = 1
                        delay_sec = self.cfg.retry_model_delay_sec

                    if (attempt - 1) < allowed_retries:
                        if can_retry_fn is not None and not can_retry_fn():
                            raise PipelineHaltError(
                                7,
                                "DIRTY_STATE_NO_RETRY",
                                f"第 {attempt} 次调用失败（{fail.reason}）且现场不再满足安全重试条件，拒绝盲目重跑",
                            ) from fail
                        if prepare_retry_fn is not None:
                            prepare_retry_fn()
                        if on_retry_log_fn is not None:
                            kind_tag = "瞬时网络/上游异常" if fail.transient_network else "模型调用异常"
                            on_retry_log_fn(
                                f"agy {kind_tag} (model={active_model}, attempt={attempt}/{allowed_retries + 1}, "
                                f"exit={fail.exit_code})，现场干净，延迟 {delay_sec:g}s 后重试: {fail.reason[:240]}"
                            )
                        if delay_sec > 0:
                            self._sleep_before_retry(delay_sec)
                        attempt += 1
                        continue

                    raise PipelineHaltError(
                        5,
                        "AGY_CALL_FAILED_AFTER_RETRY",
                        f"agy 调用重试 {attempt - 1} 次后仍失败 (exit={fail.exit_code}): {fail.reason}",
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
                    actual_model=active_model,
                    fallback_from=fallback_from,
                )

            if switched_to_fallback:
                continue

            raise PipelineHaltError(
                5,
                "AGY_CALL_FAILED",
                f"agy 调用失败: {last_failure.reason if last_failure else 'unknown'}",
            )

    def _run_single_attempt(
        self,
        *,
        cmd: List[str],
        active_model: str,
        cwd: pathlib.Path,
        artifact_prefix: pathlib.Path,
        attempt: int,
        timeout_sec: int,
    ):
        out_path = artifact_prefix.parent / f"{artifact_prefix.name}.out.json"
        err_path = artifact_prefix.parent / f"{artifact_prefix.name}.err.log"
        meta_path = artifact_prefix.parent / f"{artifact_prefix.name}.meta.json"
        if attempt >= 2:
            # 保留前一次失败现场供排障（attempt1 / attempt2 / ...，不覆盖任何既有文件）
            self._archive_triplet_non_overwriting(
                artifact_prefix,
                artifact_prefix.name,
                f"attempt{attempt - 1}",
                sep_for_index="-",
            )

        hard_limit = timeout_sec + self.cfg.hard_timeout_grace_sec
        started_iso = datetime.datetime.now().isoformat(timespec="seconds")
        t0 = time.monotonic()
        outer_timed_out = False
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
                outer_timed_out = True
                _terminate_process_group(proc)
                rc = -9

        elapsed = round(time.monotonic() - t0, 3)
        ended_iso = datetime.datetime.now().isoformat(timespec="seconds")

        raw_out = out_path.read_text(encoding="utf-8", errors="replace").strip() if out_path.is_file() else ""
        raw_err = err_path.read_text(encoding="utf-8", errors="replace") if err_path.is_file() else ""
        err_lines = [ln.strip() for ln in raw_err.splitlines() if ln.strip()]
        agy_errors = _parse_agy_error_objects(raw_err)

        envelope: Optional[Dict[str, Any]] = None
        out_json_parse_err: Optional[str] = None
        if raw_out:
            try:
                parsed_out = json.loads(raw_out)
                if isinstance(parsed_out, dict):
                    envelope = parsed_out
                else:
                    out_json_parse_err = "agy stdout JSON 顶层不是对象"
            except json.JSONDecodeError as exc:
                out_json_parse_err = f"agy stdout 不是合法 JSON: {exc}"
                # 非 0 退出时若 stdout 前部混有提示行、末尾仍有 JSON 信封行，仅提取用于错误分类
                if rc != 0:
                    for ln in reversed(raw_out.splitlines()):
                        s_ln = ln.strip()
                        if s_ln.startswith("{"):
                            try:
                                cand = json.loads(s_ln)
                                if isinstance(cand, dict):
                                    envelope = cand
                                    break
                            except json.JSONDecodeError:
                                pass

        is_succeeded = (
            not outer_timed_out
            and rc == 0
            and out_json_parse_err is None
            and envelope is not None
            and envelope.get("status") == "SUCCESS"
        )

        quota_exhausted = False
        timed_out = False
        transient_network = False
        failure_reason = ""
        if not is_succeeded:
            if outer_timed_out:
                timed_out = True
                failure_reason = f"超过外层硬超时 {hard_limit}s，已按进程组销毁"
            else:
                quota_exhausted = _is_quota_exhausted_by_whitelist(envelope, agy_errors)
                if not quota_exhausted:
                    explicit_print_timeout = (
                        (envelope is not None and envelope.get("finished_reason") == "print_timeout")
                        or any(
                            ae.get("reason") == "print_timeout" or ae.get("status") == "DEADLINE_EXCEEDED"
                            for ae in agy_errors
                        )
                    )
                    explicit_non_timeout = _has_explicit_non_timeout_error(envelope, agy_errors)
                    timed_out = bool(explicit_print_timeout or (rc == 3 and not explicit_non_timeout))

                transient_network = _is_transient_network_failure_by_whitelist(
                    envelope,
                    agy_errors,
                    raw_err,
                    timed_out=timed_out,
                    quota_exhausted=quota_exhausted,
                )

                summary = _extract_failure_summary(envelope, agy_errors, err_lines)
                if quota_exhausted:
                    failure_reason = f"agy 模型额度耗尽 (exit={rc}): {summary or 'RESOURCE_EXHAUSTED (quota)'}"
                elif timed_out:
                    failure_reason = (
                        f"agy 退出码 {rc}（--print-timeout 超时）: {summary}"
                        if summary
                        else f"agy 退出码 {rc}（--print-timeout 超时）"
                    )
                elif rc != 0:
                    failure_reason = f"agy 非零退出码 {rc}: {summary or '<empty stderr>'}"
                elif not raw_out:
                    failure_reason = "agy stdout 为空"
                elif out_json_parse_err is not None:
                    failure_reason = out_json_parse_err
                else:
                    st = envelope.get("status") if envelope is not None else None
                    err_msg = summary or f"status={st!r}"
                    failure_reason = f"agy 返回状态非 SUCCESS ({err_msg})"

        cmd_redacted = list(cmd)
        if len(cmd_redacted) >= 3:
            cmd_redacted[2] = f"<prompt:{len(cmd[2])} chars>"
        meta = {
            "attempt": attempt,
            "model": active_model,
            "started_at": started_iso,
            "ended_at": ended_iso,
            "duration_seconds": elapsed,
            "exit_code": rc,
            "timed_out": timed_out,
            "quota_exhausted": quota_exhausted,
            "transient_network": transient_network,
            "cwd": str(cwd),
            "cmd": cmd_redacted,
        }
        meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

        if not is_succeeded:
            raise _CallAttemptFailure(
                failure_reason,
                rc,
                timed_out=timed_out,
                quota_exhausted=quota_exhausted,
                transient_network=transient_network,
            )

        assert envelope is not None
        return envelope, rc, elapsed, out_path, err_path, meta_path
