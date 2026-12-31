#!/usr/bin/env python3
"""常量、白名单枚举、规范与计划文件机械唯一发现、计划表格行提取与队列解析。"""

from __future__ import annotations

from dataclasses import dataclass, field
import fnmatch
import json
import os
import pathlib
import re
from typing import Dict, List, Optional, Tuple

# 角色与模型固定配置
REVIEWER_MODEL = "claude-opus-5-5-high"
REVIEWER_FALLBACK_MODEL = "gemini-4-carbon-high"
IMPLEMENTER_MODEL = "gemini-4-carbon-high"
EFFORT_LEVEL = "high"

# 轮次与超时上限
MAX_PLAN_FIX_ROUNDS = 3  # DEC-20261221-02：方案在上一版上修订后由 2 提高到 3
MAX_IMPL_FIX_ROUNDS = 2
TIMEOUT_GEN_PROMPT_SEC = 1800
TIMEOUT_PLAN_SEC = 3000
TIMEOUT_IMPL_VERIFY_SEC = 5400
HARD_TIMEOUT_GRACE_SEC = 60
RETRY_MODEL_DELAY_SEC = 10.0
RETRY_MODEL_NETWORK_DELAYS_SEC: Tuple[float, ...] = (30.0, 60.0, 90.0, 120.0, 180.0)
RETRY_GIT_DELAY_SEC = 25.0
RETRY_GIT_MAX_RETRIES = 5

# 退出码约定
EXIT_CODE_OK = 0
EXIT_CODE_GATE = 10
EXIT_CODE_HALT = 20

# casecheck 全量核对完整命令（不写简写）
CASECHECK_CMD = [
    "python3",
    "docs/tests/tools/casecheck.py",
    "server/src/test/resources/lang",
    "--coverage",
    "docs/tests/coverage.md",
    "--reference",
    "--samples",
    "docs/design/types",
]

# 交付说明：每个计划步骤随本步一起提交 docs/delivery/<步骤>.json（格式见 docs/design/build-progress.md）。
# 调度脚本只在 VERIFY_SUITE 机械核对文件存在、format 与 step 两项；完整核对由该格式自带的 mvn test 负责。
DELIVERY_NOTE_DIR = "docs/delivery"
DELIVERY_NOTE_FORMAT = "baton-delivery/1"
DELIVERY_NOTE_MAX_BYTES = 262144

# R17 全链路白名单枚举集合
VALID_HALT_CATEGORIES = frozenset({1, 2, 3, 4, 5, 6, 7})
VALID_QUEUE_KINDS = frozenset({"USER_DECISION_GATE", "PLAN_STEP", "MILESTONE_GATE"})
VALID_GATE_STATUSES = frozenset({"OPEN", "RESOLVED"})
VALID_PHASES = frozenset({
    "PREFLIGHT",
    "GEN_PLAN_PROMPT",
    "DRAFT_PLAN",
    "REVIEW_PLAN",
    "DRY_RUN_DONE",
    "GEN_IMPL_PROMPT",
    "IMPLEMENT",
    "VERIFY_SUITE",
    "VERIFY_IMPL",
    "FIX_LOOP",
    "MERGE_STAGE_1",
    "MERGE_STAGE_2",
    "MERGE_STAGE_3",
    "NEXT_STEP",
    "COMPLETED",
})
VALID_RUN_STATUSES = frozenset({"RUNNING", "HALTED_FOR_USER", "COMPLETED", "DRY_RUN_DONE", "ABANDONED"})
VALID_RUN_MODES = frozenset({"run", "step", "dry-run-step"})
VALID_SEVERITIES = frozenset({"BLOCKING", "NON_BLOCKING"})
VALID_PROMPT_VERDICTS = frozenset({"READY", "ESCALATE_USER"})
VALID_REVIEW_VERDICTS = frozenset({"PASS", "REVISE", "ESCALATE_USER"})

# R5 永久不可放行路径模式（任何 allow_paths 均不可豁免）
NEVER_ALLOW_PATH_PATTERNS = (
    "docs/meta-logic-*.md",
    "docs/implementation-plan-*.md",
    "AGENTS.md",
    "scripts/auto-pipeline.py",
    "scripts/auto_pipeline/**",
    "docs/process/**",
    "docs/design/auto-pipeline.md",
    ".agents/**",
)

# R5 默认受保护、仅可由队列 allow_paths 显式放行的路径模式
DEFAULT_PROTECTED_PATH_PATTERNS = (
    "server/src/test/resources/lang/TC-*.json",
    "server/src/test/resources/lang/*.jsonl",
    "server/src/test/resources/lang/*.tsv",
    "server/src/test/resources/lang/**/*.jsonl",
    "server/src/test/resources/lang/**/*.tsv",
    "docs/tests/tools/**",
)


class PipelineHaltError(Exception):
    """命中停下条件时抛出的受控停机异常。"""

    def __init__(self, category: int, code: str, message: str):
        if category not in VALID_HALT_CATEGORIES:
            category = 7
            code = "INVALID_HALT_CATEGORY"
        super().__init__(f"[类别{category}:{code}] {message}")
        self.category = category
        self.code = code
        self.detail = message
        self.exit_code = EXIT_CODE_GATE if category == 6 else EXIT_CODE_HALT


@dataclass(frozen=True)
class PipelineConfig:
    repo_root: pathlib.Path
    runs_root: pathlib.Path = field(default_factory=lambda: pathlib.Path.home() / "baton-runs")
    agy_bin: str = "/Users/miao/.gemini/bin/agy"
    mysql_bin: str = "/opt/homebrew/bin/mysql"
    mysqldump_bin: str = "/opt/homebrew/bin/mysqldump"
    db_host: str = "127.0.0.1"
    db_port: int = 3306
    db_user: str = "root"
    db_password: str = ""
    db_name: str = "baton"
    port_8080: int = 8080
    retry_model_delay_sec: float = RETRY_MODEL_DELAY_SEC
    retry_model_network_delays_sec: Tuple[float, ...] = RETRY_MODEL_NETWORK_DELAYS_SEC
    retry_git_delay_sec: float = RETRY_GIT_DELAY_SEC
    retry_git_max_retries: int = RETRY_GIT_MAX_RETRIES
    hard_timeout_grace_sec: int = HARD_TIMEOUT_GRACE_SEC
    enable_osascript: bool = True

    @property
    def api_base(self) -> str:
        return f"http://127.0.0.1:{self.port_8080}"

    @property
    def worktrees_dir(self) -> pathlib.Path:
        return self.repo_root / ".worktrees"

    @property
    def queue_path(self) -> pathlib.Path:
        return self.repo_root / "docs" / "process" / "pipeline-queue.json"

    @property
    def checklist_path(self) -> pathlib.Path:
        return self.repo_root / "docs" / "process" / "review-checklist.md"

    @property
    def decisions_path(self) -> pathlib.Path:
        return self.repo_root / "docs" / "process" / "decisions.md"

    @property
    def settings_template_path(self) -> pathlib.Path:
        return self.repo_root / "scripts" / "auto_pipeline" / "settings" / "agy-autonomous-settings.json"

    @property
    def schemas_dir(self) -> pathlib.Path:
        return self.repo_root / "scripts" / "auto_pipeline" / "schemas"

    @property
    def completed_ledger_path(self) -> pathlib.Path:
        return self.runs_root / "completed-steps.jsonl"


@dataclass(frozen=True)
class QueueItem:
    item_id: str
    kind: str
    title: str
    status: Optional[str] = None
    allow_paths: Tuple[str, ...] = ()
    note: Optional[str] = None


@dataclass(frozen=True)
class PlanStepInfo:
    step_id: str
    raw_row: str
    what_to_do: str
    acceptance: str
    spec_section: str
    case_groups: Tuple[str, ...]


def build_subprocess_env(extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
    """R7：所有子进程统一注入 BATON_AUTO_PIPELINE=1 与 PYTHONDONTWRITEBYTECODE=1。"""
    env = os.environ.copy()
    env["BATON_AUTO_PIPELINE"] = "1"
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    if extra:
        env.update(extra)
    return env


def step_slug(step_id: str) -> str:
    slug = re.sub(r"[^A-Za-z0-9._-]", "_", step_id.strip())
    if not slug:
        raise PipelineHaltError(7, "INVALID_STEP_ID", f"非法的步骤编号: {step_id!r}")
    return slug


def step_underscore(step_id: str) -> str:
    s = re.sub(r"[^A-Za-z0-9_]", "_", step_id.strip())
    if not s:
        raise PipelineHaltError(7, "INVALID_STEP_ID", f"非法的步骤编号: {step_id!r}")
    return s


def delivery_note_rel(step_id: str) -> str:
    """本步交付说明在仓库中的相对路径（POSIX 分隔符）。"""
    return f"{DELIVERY_NOTE_DIR}/{step_slug(step_id)}.json"


def match_path_pattern(rel_posix_path: str, pattern: str) -> bool:
    """按路径分段精确匹配 glob（支持单段 * 与跨段 **）。"""
    norm_path = rel_posix_path.strip("/")
    norm_pat = pattern.strip("/")
    if not norm_pat:
        return False
    path_parts = norm_path.split("/") if norm_path else []
    pat_parts = norm_pat.split("/")

    memo: Dict[Tuple[int, int], bool] = {}

    def _rec(pi: int, qi: int) -> bool:
        key = (pi, qi)
        if key in memo:
            return memo[key]
        if qi == len(pat_parts):
            ans = pi == len(path_parts)
        elif pat_parts[qi] == "**":
            ans = _rec(pi, qi + 1) or (pi < len(path_parts) and _rec(pi + 1, qi))
        elif pi < len(path_parts) and fnmatch.fnmatchcase(path_parts[pi], pat_parts[qi]):
            ans = _rec(pi + 1, qi + 1)
        else:
            ans = False
        memo[key] = ans
        return ans

    return _rec(0, 0)


def is_never_allow_path(rel_posix_path: str) -> bool:
    return any(match_path_pattern(rel_posix_path, pat) for pat in NEVER_ALLOW_PATH_PATTERNS)


def discover_spec_and_plan(repo_root: pathlib.Path) -> Tuple[str, str]:
    """R16：按通配符机械定位唯一规范文件与唯一实施计划文件（不写死版本号）。"""
    docs_dir = repo_root / "docs"
    specs = sorted(docs_dir.glob("meta-logic-v*.md"))
    plans = sorted(docs_dir.glob("implementation-plan-v*.md"))
    if len(specs) != 1:
        names = [p.name for p in specs]
        raise PipelineHaltError(
            7,
            "SPEC_DISCOVERY_NOT_UNIQUE",
            f"docs/meta-logic-v*.md 必须恰好匹配 1 个文件，实际 {len(specs)} 个: {names}",
        )
    if len(plans) != 1:
        names = [p.name for p in plans]
        raise PipelineHaltError(
            7,
            "PLAN_DISCOVERY_NOT_UNIQUE",
            f"docs/implementation-plan-v*.md 必须恰好匹配 1 个文件，实际 {len(plans)} 个: {names}",
        )
    spec_rel = specs[0].relative_to(repo_root).as_posix()
    plan_rel = plans[0].relative_to(repo_root).as_posix()
    return spec_rel, plan_rel


def extract_plan_step_row(plan_path: pathlib.Path, step_id: str) -> PlanStepInfo:
    """R1：从实施计划表格中按 `| x.y |` 机械提取唯一一行，不是恰好一行就停下。"""
    if not plan_path.is_file():
        raise PipelineHaltError(7, "PLAN_FILE_MISSING", f"实施计划文件不存在: {plan_path}")
    text = plan_path.read_text(encoding="utf-8")
    row_re = re.compile(r"^\|\s*" + re.escape(step_id.strip()) + r"\s*\|")
    matched_lines = [ln.strip() for ln in text.splitlines() if row_re.match(ln.strip())]
    if len(matched_lines) != 1:
        raise PipelineHaltError(
            7,
            "PLAN_STEP_ROW_NOT_UNIQUE",
            f"计划文件中匹配步骤 '| {step_id} |' 的行必须恰好为 1 行，实际匹配 {len(matched_lines)} 行",
        )
    raw_row = matched_lines[0]
    cells = [c.strip() for c in raw_row.strip("|").split("|")]
    if len(cells) != 4:
        raise PipelineHaltError(
            7,
            "PLAN_STEP_ROW_MALFORMED",
            f"计划步骤 '{step_id}' 表格行列数应为 4 列，实际 {len(cells)} 列: {raw_row}",
        )
    _, what_to_do, acceptance, spec_section = cells
    tc_matches = re.findall(r"\bTC-[A-Z0-9-]+\b", f"{what_to_do} {acceptance}")
    seen: List[str] = []
    for tc in tc_matches:
        if tc not in seen:
            seen.append(tc)
    return PlanStepInfo(
        step_id=step_id.strip(),
        raw_row=raw_row,
        what_to_do=what_to_do,
        acceptance=acceptance,
        spec_section=spec_section,
        case_groups=tuple(seen),
    )


def build_requirement_raw_text(step_info: PlanStepInfo) -> str:
    """R1：构造步骤建单的固定原话全文。"""
    groups = "、".join(step_info.case_groups) if step_info.case_groups else "—"
    return (
        f"实现 Baton 计划第 {step_info.step_id} 步\n\n"
        f"计划表格行原文：\n{step_info.raw_row}\n"
        f"对应规范章节：{step_info.spec_section}\n"
        f"用例组：{groups}"
    )


def load_pipeline_queue(queue_path: pathlib.Path) -> List[QueueItem]:
    """R13、R17：按严格白名单解析 pipeline-queue.json，未知键或未知类型一律判停。"""
    if not queue_path.is_file():
        raise PipelineHaltError(7, "QUEUE_FILE_MISSING", f"队列文件不存在: {queue_path}")
    try:
        raw = json.loads(queue_path.read_text(encoding="utf-8"))
    except Exception as exc:
        raise PipelineHaltError(7, "QUEUE_JSON_INVALID", f"队列文件 JSON 解析失败: {exc}") from exc

    if not isinstance(raw, dict):
        raise PipelineHaltError(7, "QUEUE_NOT_OBJECT", "队列顶层必须是 JSON 对象")
    allowed_top = {"schema_version", "items"}
    unknown_top = set(raw.keys()) - allowed_top
    if unknown_top:
        raise PipelineHaltError(7, "QUEUE_UNKNOWN_TOP_KEY", f"队列存在未知顶层键: {sorted(unknown_top)}")
    if raw.get("schema_version") != 1:
        raise PipelineHaltError(7, "QUEUE_SCHEMA_VERSION_INVALID", f"不支持的队列 schema_version: {raw.get('schema_version')!r}")
    items_raw = raw.get("items")
    if not isinstance(items_raw, list) or not items_raw:
        raise PipelineHaltError(7, "QUEUE_ITEMS_EMPTY", "队列 items 必须是非空数组")

    allowed_item_keys = {"id", "kind", "title", "status", "allow_paths", "note"}
    seen_ids = set()
    items: List[QueueItem] = []
    for idx, entry in enumerate(items_raw):
        if not isinstance(entry, dict):
            raise PipelineHaltError(7, "QUEUE_ITEM_NOT_OBJECT", f"队列第 {idx} 项不是 JSON 对象")
        extra_keys = set(entry.keys()) - allowed_item_keys
        if extra_keys:
            raise PipelineHaltError(7, "QUEUE_ITEM_UNKNOWN_KEY", f"队列第 {idx} 项存在未知键: {sorted(extra_keys)}")

        item_id = entry.get("id")
        kind = entry.get("kind")
        title = entry.get("title")
        if not isinstance(item_id, str) or not item_id.strip():
            raise PipelineHaltError(7, "QUEUE_ITEM_ID_INVALID", f"队列第 {idx} 项缺少非空字符串 id")
        if item_id in seen_ids:
            raise PipelineHaltError(7, "QUEUE_ITEM_ID_DUPLICATE", f"队列出现重复 id: {item_id}")
        seen_ids.add(item_id)

        if not isinstance(kind, str) or kind not in VALID_QUEUE_KINDS:
            raise PipelineHaltError(7, "QUEUE_ITEM_KIND_UNKNOWN", f"队列项 {item_id} 类型未知（白名单拒绝）: {kind!r}")
        if not isinstance(title, str) or not title.strip():
            raise PipelineHaltError(7, "QUEUE_ITEM_TITLE_INVALID", f"队列项 {item_id} 缺少非空字符串 title")

        status = entry.get("status")
        allow_paths_raw = entry.get("allow_paths", [])
        note = entry.get("note")
        if note is not None and not isinstance(note, str):
            raise PipelineHaltError(7, "QUEUE_ITEM_NOTE_INVALID", f"队列项 {item_id} 的 note 必须是字符串")

        if kind in ("USER_DECISION_GATE", "MILESTONE_GATE"):
            if not isinstance(status, str) or status not in VALID_GATE_STATUSES:
                raise PipelineHaltError(
                    7,
                    "QUEUE_GATE_STATUS_INVALID",
                    f"门禁项 {item_id} 的 status 必须为 OPEN 或 RESOLVED，实际: {status!r}",
                )
            if "allow_paths" in entry:
                raise PipelineHaltError(7, "QUEUE_GATE_ALLOW_PATHS_FORBIDDEN", f"门禁项 {item_id} 不允许配置 allow_paths")
            allow_paths: Tuple[str, ...] = ()
        else:
            if status is not None:
                raise PipelineHaltError(7, "QUEUE_STEP_STATUS_FORBIDDEN", f"PLAN_STEP 项 {item_id} 不配置静态 status: {status!r}")
            if not isinstance(allow_paths_raw, list) or any(not isinstance(p, str) or not p.strip() for p in allow_paths_raw):
                raise PipelineHaltError(7, "QUEUE_ALLOW_PATHS_INVALID", f"队列项 {item_id} 的 allow_paths 必须是非空字符串数组")
            # R5：规范、计划、AGENTS.md 和框架自身永远不可放行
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
            for pat in allow_paths_raw:
                if is_never_allow_path(pat) or any(match_path_pattern(probe, pat) for probe in forbidden_probes):
                    raise PipelineHaltError(
                        4,
                        "ALLOW_PATHS_OVERLAPS_NEVER_ALLOW",
                        f"队列项 {item_id} 的 allow_paths 企图放行永久受保护路径: {pat!r}",
                    )
            allow_paths = tuple(allow_paths_raw)

        items.append(
            QueueItem(
                item_id=item_id.strip(),
                kind=kind,
                title=title.strip(),
                status=status,
                allow_paths=allow_paths,
                note=note,
            )
        )
    return items
