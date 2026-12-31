#!/usr/bin/env python3
"""提交 4 单元与反例测试：覆盖 config / agy_runner / guards / worktrees / notifier 全部正例与反例。"""

import json
import os
import pathlib
import subprocess
import sys
from unittest import mock
import unittest

# 确保从任意工作目录运行 unittest discover 均可导入 scripts.auto_pipeline
SCRIPTS_DIR = pathlib.Path(__file__).resolve().parents[2]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from auto_pipeline.agy_runner import (
    AgyRunner,
    _is_quota_exhausted_by_whitelist,
    _parse_agy_error_objects,
    validate_against_schema,
    validate_structured_semantics,
)
from auto_pipeline.config import (
    RETRY_GIT_DELAY_SEC,
    RETRY_GIT_MAX_RETRIES,
    RETRY_MODEL_NETWORK_DELAYS_SEC,
    TIMEOUT_GEN_PROMPT_SEC,
    TIMEOUT_IMPL_VERIFY_SEC,
    TIMEOUT_PLAN_SEC,
    PipelineConfig,
    PipelineHaltError,
    PlanStepInfo,
    build_requirement_raw_text,
    discover_spec_and_plan,
    extract_plan_step_row,
    load_pipeline_queue,
)
from auto_pipeline.guards import (
    _maven_version_sort_key,
    capture_db_snapshot,
    capture_readonly_git_snapshot,
    check_protected_paths,
    derive_latest_flyway_version,
    derive_registered_workbench_cases,
    git_fetch_origin,
    git_ls_remote_heads,
    has_new_flyway_migrations,
    inspect_live_java_listeners,
    list_temp_check_databases,
    parse_casecheck_total_cases,
    parse_git_diff_name_status_z,
    parse_lsof_java_listeners,
    parse_surefire_summaries,
    verify_db_snapshot_unchanged,
    verify_java_listeners_guard,
    verify_main_anchored,
    verify_no_temp_check_databases,
    verify_post_restart_db_snapshot,
    verify_readonly_git_unchanged,
    verify_step_commit_and_push,
)
from auto_pipeline.notifier import (
    PipelineLock,
    append_non_blocking_observations,
    is_pid_alive_via_ps,
    load_validated_state,
    save_validated_state,
)
from auto_pipeline.prompts import (
    build_gen_impl_prompt,
    build_gen_plan_prompt,
    build_draft_plan_prompt,
    build_review_plan_prompt,
    build_verify_impl_prompt,
)
from auto_pipeline.worktrees import (
    prepare_detached_worktree,
    prepare_step_worktree,
    remove_worktree_if_exists,
    safe_remove_tmp_baton_dir,
)

FAKE_AGY_PATH = pathlib.Path(__file__).resolve().parent / "fake_agy.py"


def _make_sample_state() -> dict:
    return {
        "schema_version": 1,
        "run_id": "20261216-140000",
        "mode": "run",
        "status": "RUNNING",
        "step_id": "3.1",
        "phase": "IMPLEMENT",
        "plan_fix_round": 0,
        "impl_fix_round": 0,
        "subgoal_index": 0,
        "subgoal_total": 1,
        "req_code": "REQ-20261216-999",
        "base_main_sha": "a" * 64,
        "prev_branch_anchor_sha": "a" * 64,
        "suite_sha": None,
        "verified_sha": None,
        "pre_restart_pid": None,
        "declared_db_delta": None,
        "completed_steps": [],
        "halt_category": None,
        "halt_code": None,
        "halt_reason": None,
        "updated_at": "2026-12-16T14:00:00",
    }


class TestConfigAndWhitelists(unittest.TestCase):
    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-cfg-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.tmp_root.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        safe_remove_tmp_baton_dir(self.tmp_root)

    def test_calibrated_timeout_constants(self):
        self.assertEqual(TIMEOUT_GEN_PROMPT_SEC, 1800)
        self.assertEqual(TIMEOUT_PLAN_SEC, 3000)
        self.assertEqual(TIMEOUT_IMPL_VERIFY_SEC, 5400)
        self.assertEqual(RETRY_GIT_DELAY_SEC, 25.0)
        self.assertEqual(RETRY_GIT_MAX_RETRIES, 5)
        self.assertEqual(RETRY_MODEL_NETWORK_DELAYS_SEC, (30.0, 60.0, 90.0, 120.0, 180.0))

    def test_remote_git_retries_recover_from_transient_ssh_errors_and_halt_after_exhaustion(self):
        """DEC-20261230-01：远端 Git 操作按 25s 间隔连续重试最多 5 次；中途恢复即成功，耗尽后才抛第 5 类停机。"""
        ssh_err = (
            "ssh: connect to host github.com port 22: Undefined error: 0\n"
            "fatal: Could not read from remote repository.\n"
        )
        sample_head = "a" * 64 + "\trefs/heads/main\n"

        # 1. 正例：git_ls_remote_heads 前 4 次失败（含 SSH 报错与子进程超时），第 5 次（第 4 次重试）恢复成功
        ls_calls = {"n": 0}
        ls_sleeps = []

        def _flaky_ls_remote(cmd, **_kwargs):
            ls_calls["n"] += 1
            if ls_calls["n"] in (1, 2, 4):
                return subprocess.CompletedProcess(cmd, 128, stdout="", stderr=ssh_err)
            if ls_calls["n"] == 3:
                raise subprocess.TimeoutExpired(cmd, 60)
            return subprocess.CompletedProcess(cmd, 0, stdout=sample_head, stderr="")

        with mock.patch("auto_pipeline.guards._run_cmd", side_effect=_flaky_ls_remote), mock.patch(
            "auto_pipeline.guards.time.sleep", side_effect=lambda s: ls_sleeps.append(s)
        ):
            heads = git_ls_remote_heads(self.tmp_root)
        self.assertEqual(heads, [sample_head.strip()])
        self.assertEqual(ls_calls["n"], 5)
        self.assertEqual(ls_sleeps, [25.0, 25.0, 25.0, 25.0])

        # 2. 反例：git_ls_remote_heads 连续 1 + 5 = 6 次全部失败 -> 休眠 5 次后抛第 5 类 GIT_LS_REMOTE_FAILED
        exhaust_calls = {"n": 0}
        exhaust_sleeps = []

        def _always_fail_ls_remote(cmd, **_kwargs):
            exhaust_calls["n"] += 1
            return subprocess.CompletedProcess(cmd, 128, stdout="", stderr=ssh_err)

        with mock.patch("auto_pipeline.guards._run_cmd", side_effect=_always_fail_ls_remote), mock.patch(
            "auto_pipeline.guards.time.sleep", side_effect=lambda s: exhaust_sleeps.append(s)
        ):
            with self.assertRaises(PipelineHaltError) as ctx_ls:
                git_ls_remote_heads(self.tmp_root)
        self.assertEqual(ctx_ls.exception.category, 5)
        self.assertEqual(ctx_ls.exception.code, "GIT_LS_REMOTE_FAILED")
        self.assertIn("重试 5 次（间隔 25s）后仍失败", ctx_ls.exception.detail)
        self.assertEqual(exhaust_calls["n"], 6)
        self.assertEqual(exhaust_sleeps, [25.0] * 5)

        # 3. 正例 + 反例：git_fetch_origin 前 3 次失败第 4 次成功；连续 6 次失败抛第 5 类 GIT_FETCH_FAILED
        fetch_calls = {"n": 0}
        fetch_sleeps = []

        def _flaky_fetch(cmd, **_kwargs):
            fetch_calls["n"] += 1
            if fetch_calls["n"] <= 3:
                return subprocess.CompletedProcess(cmd, 128, stdout="", stderr=ssh_err)
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        with mock.patch("auto_pipeline.guards._run_cmd", side_effect=_flaky_fetch), mock.patch(
            "auto_pipeline.guards.time.sleep", side_effect=lambda s: fetch_sleeps.append(s)
        ):
            git_fetch_origin(self.tmp_root, retry_delay_sec=30.0, max_retries=5)
        self.assertEqual(fetch_calls["n"], 4)
        self.assertEqual(fetch_sleeps, [30.0, 30.0, 30.0])

        with mock.patch("auto_pipeline.guards._run_cmd", side_effect=_always_fail_ls_remote), mock.patch(
            "auto_pipeline.guards.time.sleep", side_effect=lambda _s: None
        ):
            with self.assertRaises(PipelineHaltError) as ctx_fetch:
                git_fetch_origin(self.tmp_root, retry_delay_sec=25.0, max_retries=4)
        self.assertEqual(ctx_fetch.exception.category, 5)
        self.assertEqual(ctx_fetch.exception.code, "GIT_FETCH_FAILED")
        self.assertIn("重试 4 次（间隔 25s）后仍失败", ctx_fetch.exception.detail)

    def test_safe_remove_tmp_baton_rejects_outside_paths(self):
        with self.assertRaises(ValueError):
            safe_remove_tmp_baton_dir("/tmp/not-baton-dir")
        with self.assertRaises(ValueError):
            safe_remove_tmp_baton_dir(str(pathlib.Path.home() / "baton-runs"))
        with self.assertRaises(ValueError):
            safe_remove_tmp_baton_dir("/tmp/baton-pipeline-test-x/../evil")
        with self.assertRaises(ValueError):
            safe_remove_tmp_baton_dir("/tmp/baton-")

    def test_discover_spec_and_plan_unique_and_ambiguous(self):
        docs = self.tmp_root / "docs"
        docs.mkdir(parents=True)
        spec_name = "meta-logic-" + "v" + "9.99.md"
        plan_name = "implementation-plan-" + "v" + "99.md"
        (docs / spec_name).write_text("# spec\n", encoding="utf-8")
        (docs / plan_name).write_text("# plan\n", encoding="utf-8")
        spec_rel, plan_rel = discover_spec_and_plan(self.tmp_root)
        self.assertEqual(spec_rel, f"docs/{spec_name}")
        self.assertEqual(plan_rel, f"docs/{plan_name}")

        # 反例：出现两份规范文件时判停
        dup_spec = "meta-logic-" + "v" + "10.0.md"
        (docs / dup_spec).write_text("# dup\n", encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as ctx:
            discover_spec_and_plan(self.tmp_root)
        self.assertEqual(ctx.exception.code, "SPEC_DISCOVERY_NOT_UNIQUE")

    def test_extract_plan_step_row_and_requirement_raw_text(self):
        plan_file = self.tmp_root / "plan.md"
        plan_file.write_text(
            "| 步骤 | 做什么 | 验收 | 规范 |\n"
            "|---|---|---|---|\n"
            "| 3.2 | 链接：解析依赖树；L1、L2 | TC-LINK 全部通过 | 五、3 |\n",
            encoding="utf-8",
        )
        info = extract_plan_step_row(plan_file, "3.2")
        self.assertEqual(info.spec_section, "五、3")
        self.assertEqual(info.case_groups, ("TC-LINK",))
        raw_txt = build_requirement_raw_text(info)
        self.assertIn("实现 Baton 计划第 3.2 步", raw_txt)
        self.assertIn("| 3.2 | 链接：解析依赖树；L1、L2 | TC-LINK 全部通过 | 五、3 |", raw_txt)
        self.assertIn("对应规范章节：五、3", raw_txt)
        self.assertIn("用例组：TC-LINK", raw_txt)

        # 反例：找不到步骤行或重复行一律判停
        with self.assertRaises(PipelineHaltError) as ctx_miss:
            extract_plan_step_row(plan_file, "9.9")
        self.assertEqual(ctx_miss.exception.code, "PLAN_STEP_ROW_NOT_UNIQUE")

    def test_queue_whitelist_rejects_unknown_kind_and_forbidden_allow_paths(self):
        q_path = self.tmp_root / "queue.json"
        # 反例 1：未知条目类型（R17 白名单）
        q_path.write_text(
            json.dumps({
                "schema_version": 1,
                "items": [{"id": "x", "kind": "UNKNOWN_GATE_TYPE", "title": "bad"}],
            }),
            encoding="utf-8",
        )
        with self.assertRaises(PipelineHaltError) as ctx1:
            load_pipeline_queue(q_path)
        self.assertEqual(ctx1.exception.code, "QUEUE_ITEM_KIND_UNKNOWN")

        # 反例 2：allow_paths 企图放行规范或 AGENTS.md
        q_path.write_text(
            json.dumps({
                "schema_version": 1,
                "items": [{"id": "3.0", "kind": "PLAN_STEP", "title": "bad", "allow_paths": ["AGENTS.md"]}],
            }),
            encoding="utf-8",
        )
        with self.assertRaises(PipelineHaltError) as ctx2:
            load_pipeline_queue(q_path)
        self.assertEqual(ctx2.exception.code, "ALLOW_PATHS_OVERLAPS_NEVER_ALLOW")


class TestNotifierStateAndLock(unittest.TestCase):
    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-lock-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.tmp_root.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        safe_remove_tmp_baton_dir(self.tmp_root)

    def test_state_atomic_save_and_whitelist_rejects_unknown_phase(self):
        state_path = self.tmp_root / "state.json"
        st = _make_sample_state()
        save_validated_state(state_path, st)
        loaded = load_validated_state(state_path)
        self.assertEqual(loaded["phase"], "IMPLEMENT")

        # 反例：state.json 被写入未知阶段名（R17 白名单）
        bad = dict(loaded)
        bad["phase"] = "UNRECOGNIZED_MAGIC_PHASE"
        state_path.write_text(json.dumps(bad), encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as ctx:
            load_validated_state(state_path)
        self.assertEqual(ctx.exception.code, "STATE_UNKNOWN_PHASE")

        # 反例：state.json 多出未知字段
        bad2 = dict(loaded)
        bad2["extra_unlisted_field"] = 123
        state_path.write_text(json.dumps(bad2), encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as ctx2:
            load_validated_state(state_path)
        self.assertEqual(ctx2.exception.code, "STATE_UNKNOWN_KEYS")

    def test_stale_lock_takeover_and_active_lock_rejection(self):
        # 1. 残留锁（进程 999991 不存在）应被安全接管
        lock_file = self.tmp_root / ".pipeline.lock"
        lock_file.write_text(
            json.dumps({"pid": 999991, "run_id": "old-crashed", "started_at": "2026-12-16T00:00:00"}),
            encoding="utf-8",
        )
        lock1 = PipelineLock(self.tmp_root, "new-run", pid_alive_fn=lambda pid: pid == 888888)
        taken_pid = lock1.acquire()
        self.assertEqual(taken_pid, 999991)
        lock1.release()
        self.assertFalse(lock_file.exists())

        # 2. 反例：活跃锁（持有进程 888888 仍存活）必须拒绝启动
        lock_file.write_text(
            json.dumps({"pid": 888888, "run_id": "active-run", "started_at": "2026-12-16T01:00:00"}),
            encoding="utf-8",
        )
        lock2 = PipelineLock(self.tmp_root, "second-run", pid_alive_fn=lambda pid: pid == 888888)
        with self.assertRaises(PipelineHaltError) as ctx:
            lock2.acquire()
        self.assertEqual(ctx.exception.code, "PIPELINE_ALREADY_RUNNING")

    def test_append_non_blocking_observations(self):
        cnt = append_non_blocking_observations(
            self.tmp_root,
            step_id="3.1",
            phase="VERIFY_IMPL",
            round_num=0,
            findings=[
                {"severity": "NON_BLOCKING", "title": "命名观察", "location": "Foo.java", "detail": "后续阶段可提取公共常量"},
                {"severity": "BLOCKING", "title": "阻塞项", "location": "Bar.java", "detail": "不应写入 observations"},
            ],
        )
        self.assertEqual(cnt, 1)
        obs_txt = (self.tmp_root / "observations.md").read_text(encoding="utf-8")
        self.assertIn("命名观察", obs_txt)
        self.assertNotIn("不应写入 observations", obs_txt)


class TestAgyRunnerAndSchemaValidation(unittest.TestCase):
    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-agy-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.tmp_root.mkdir(parents=True, exist_ok=True)
        os.chmod(FAKE_AGY_PATH, 0o755)

        # 建立伪造的 repo_root 结构（含 settings 与 schema）
        self.repo_root = self.tmp_root / "repo"
        settings_dir = self.repo_root / "scripts" / "auto_pipeline" / "settings"
        schemas_dir = self.repo_root / "scripts" / "auto_pipeline" / "schemas"
        settings_dir.mkdir(parents=True)
        schemas_dir.mkdir(parents=True)
        (settings_dir / "agy-autonomous-settings.json").write_text(
            json.dumps({"toolPermission": "always-proceed", "enableTerminalSandbox": False}),
            encoding="utf-8",
        )
        self.review_schema_path = schemas_dir / "review_test.schema.json"
        self.review_schema = {
            "type": "object",
            "required": ["verdict", "needs_spec_change", "needs_product_decision", "findings", "summary_markdown"],
            "additionalProperties": False,
            "properties": {
                "verdict": {"type": "string", "enum": ["PASS", "REVISE", "ESCALATE_USER"]},
                "needs_spec_change": {"type": "boolean"},
                "needs_product_decision": {"type": "boolean"},
                "summary_markdown": {"type": "string", "minLength": 1},
                "findings": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "required": ["severity", "title", "detail"],
                        "additionalProperties": False,
                        "properties": {
                            "severity": {"type": "string", "enum": ["BLOCKING", "NON_BLOCKING"]},
                            "title": {"type": "string", "minLength": 1},
                            "detail": {"type": "string", "minLength": 1},
                        },
                    },
                },
            },
        }
        self.review_schema_path.write_text(json.dumps(self.review_schema), encoding="utf-8")

        self.fake_state_path = self.tmp_root / "fake_agy_state.json"
        os.environ["FAKE_AGY_STATE_FILE"] = str(self.fake_state_path)
        self.cfg = PipelineConfig(
            repo_root=self.repo_root,
            runs_root=self.tmp_root / "runs",
            agy_bin=str(FAKE_AGY_PATH),
            retry_model_delay_sec=0.05,
            retry_model_network_delays_sec=(0.01, 0.02, 0.03, 0.04, 0.05),
            hard_timeout_grace_sec=1,
            enable_osascript=False,
        )
        self.runner = AgyRunner(self.cfg)

    def tearDown(self):
        os.environ.pop("FAKE_AGY_STATE_FILE", None)
        safe_remove_tmp_baton_dir(self.tmp_root)

    def _write_fake_calls(self, calls: list) -> None:
        self.fake_state_path.write_text(json.dumps({"cursor": 0, "calls": calls}), encoding="utf-8")

    def test_exit_3_timeout_and_retry_at_most_once(self):
        # 反例：连续退出码 3，验证只重试 1 次（总调用次数恰好为 2）后抛第 5 类停机
        self._write_fake_calls([{"mode": "exit_3"}, {"mode": "exit_3"}, {"mode": "ok"}])
        with self.assertRaises(PipelineHaltError) as ctx:
            self.runner.run(
                prompt_text="test",
                model="claude-opus-5-5-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "c1",
                timeout_sec=5,
            )
        self.assertEqual(ctx.exception.category, 5)
        self.assertEqual(ctx.exception.code, "AGY_CALL_FAILED_AFTER_RETRY")
        recorded = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(recorded), 2)
        self.assertEqual(recorded[0]["env_auto"], "1")
        self.assertEqual(recorded[0]["env_nobc"], "1")

    def test_retry_once_succeeds_and_dirty_worktree_forbids_retry(self):
        # 1. 第 1 次失败、第 2 次成功
        self._write_fake_calls([{"mode": "exit_1"}, {"mode": "ok"}])
        res = self.runner.run(
            prompt_text="test",
            model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=self.tmp_root / "out" / "c_ok",
            timeout_sec=5,
            can_retry_fn=lambda: True,
        )
        self.assertEqual(res.attempt, 2)
        self.assertTrue((self.tmp_root / "out" / "c_ok.attempt1.meta.json").is_file())

        # 2. 反例：工作树已脏（can_retry_fn 返回 False）时绝不重试，仅调用 1 次即停机
        self._write_fake_calls([{"mode": "exit_1"}, {"mode": "ok"}])
        with self.assertRaises(PipelineHaltError) as ctx:
            self.runner.run(
                prompt_text="test",
                model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "c_dirty",
                timeout_sec=5,
                can_retry_fn=lambda: False,
            )
        self.assertEqual(ctx.exception.code, "DIRTY_STATE_NO_RETRY")
        recorded = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(recorded), 1)

    def test_outer_hard_timeout_kills_process_group(self):
        # 反例：外层硬超时触发并按进程组一并销毁孙进程
        child_pid_file = self.tmp_root / "grandchild.pid"
        self._write_fake_calls([
            {"mode": "sleep", "sleep_sec": 30, "spawn_child_pid_file": str(child_pid_file)},
        ])
        with self.assertRaises(PipelineHaltError) as ctx:
            self.runner.run(
                prompt_text="sleep test",
                model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "c_timeout",
                timeout_sec=1,
                can_retry_fn=lambda: False,
            )
        self.assertEqual(ctx.exception.code, "DIRTY_STATE_NO_RETRY")
        self.assertTrue(child_pid_file.is_file())
        grandchild_pid = int(child_pid_file.read_text(encoding="utf-8").strip())
        self.assertFalse(is_pid_alive_via_ps(grandchild_pid), "进程组硬超时后派生子进程应当已被销毁")

    def test_status_error_and_non_json_stdout_rejected(self):
        # 反例 1：status: ERROR
        self._write_fake_calls([{"mode": "status_error"}])
        with self.assertRaises(PipelineHaltError) as ctx1:
            self.runner.run(
                prompt_text="err",
                model="claude-opus-5-5-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "c_st_err",
                timeout_sec=5,
                can_retry_fn=lambda: False,
            )
        self.assertEqual(ctx1.exception.category, 7)

        # 反例 2：stdout 不是 JSON
        self._write_fake_calls([{"mode": "non_json"}, {"mode": "non_json"}])
        with self.assertRaises(PipelineHaltError) as ctx2:
            self.runner.run(
                prompt_text="nonjson",
                model="claude-opus-5-5-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "c_nonjson",
                timeout_sec=5,
            )
        self.assertEqual(ctx2.exception.code, "AGY_CALL_FAILED_AFTER_RETRY")

    def test_schema_missing_field_unknown_enum_and_pass_with_blocking_rejected(self):
        # 反例 1：缺必填键
        with self.assertRaises(PipelineHaltError) as c1:
            validate_against_schema({"verdict": "PASS"}, self.review_schema)
        self.assertEqual(c1.exception.code, "SCHEMA_REQUIRED_KEY_MISSING")

        # 反例 2：未知枚举值（R17 白名单）
        bad_enum = {
            "verdict": "PASS_WITH_COMMENTS",
            "needs_spec_change": False,
            "needs_product_decision": False,
            "summary_markdown": "x",
            "findings": [],
        }
        with self.assertRaises(PipelineHaltError) as c2:
            validate_against_schema(bad_enum, self.review_schema)
        self.assertEqual(c2.exception.code, "SCHEMA_ENUM_UNKNOWN")

        # 反例 3：多出未知字段
        bad_extra = {
            "verdict": "PASS",
            "needs_spec_change": False,
            "needs_product_decision": False,
            "summary_markdown": "x",
            "findings": [],
            "unexpected_key": 1,
        }
        with self.assertRaises(PipelineHaltError) as c3:
            validate_against_schema(bad_extra, self.review_schema)
        self.assertEqual(c3.exception.code, "SCHEMA_UNKNOWN_KEY")

        # 反例 4：PASS 却带 BLOCKING（R9 & R12 自相矛盾判停）
        contradiction_pass = {
            "verdict": "PASS",
            "needs_spec_change": False,
            "needs_product_decision": False,
            "summary_markdown": "pass with bug",
            "findings": [{"severity": "BLOCKING", "title": "bug", "detail": "need fix"}],
        }
        validate_against_schema(contradiction_pass, self.review_schema)
        with self.assertRaises(PipelineHaltError) as c4:
            validate_structured_semantics(contradiction_pass, "REVIEW_PLAN")
        self.assertEqual(c4.exception.code, "VERDICT_CONTRADICTION")

        # 反例 5：REVISE 却无 BLOCKING
        contradiction_revise = {
            "verdict": "REVISE",
            "needs_spec_change": False,
            "needs_product_decision": False,
            "summary_markdown": "revise without blocking",
            "findings": [{"severity": "NON_BLOCKING", "title": "note", "detail": "minor"}],
        }
        with self.assertRaises(PipelineHaltError) as c5:
            validate_structured_semantics(contradiction_revise, "REVIEW_PLAN")
        self.assertEqual(c5.exception.code, "VERDICT_CONTRADICTION")

    def test_generated_prompts_allow_prohibition_mentions_and_behavior_guards_enforce(self):
        # 正例：方案提示词、子目标、fix_subgoals 含“严禁执行 ./bin/restart.sh”“不要调用 scripts/req-cli.py”时语义校验通过
        reminder_txt = (
            "本子目标只改服务层代码；严禁执行 `./bin/restart.sh`、`./bin/start.sh`、`./bin/stop.sh`；"
            "不要调用 `scripts/req-cli.py`（包括 `req-cli.py create` 与 `req-cli.py update`）。"
        )
        validate_structured_semantics(
            {
                "verdict": "READY",
                "needs_spec_change": False,
                "needs_product_decision": False,
                "plan_prompt_markdown": reminder_txt,
                "escalation_reason": "",
            },
            "GEN_PLAN_PROMPT",
        )
        validate_structured_semantics(
            {
                "verdict": "READY",
                "needs_spec_change": False,
                "needs_product_decision": False,
                "escalation_reason": "",
                "subgoals": [{"id": "sg1", "title": "子目标 1", "prompt_markdown": reminder_txt}],
            },
            "GEN_IMPL_PROMPT",
        )
        validate_structured_semantics(
            {
                "verdict": "REVISE",
                "needs_spec_change": False,
                "needs_product_decision": False,
                "findings": [{"severity": "BLOCKING", "title": "需修复", "location": "A.java", "detail": "补充校验"}],
                "fix_subgoals": [{"id": "fix1", "title": "修正 1", "prompt_markdown": reminder_txt}],
                "declared_db_delta": None,
                "review_markdown": "# 需修正\n\n## 与提示不一致之处\n无\n",
            },
            "VERIFY_IMPL",
        )

        # 核对三个提示词组装器均已改为“硬性红线由实施模板统一注入...不必重复禁止事项”
        step_info = PlanStepInfo(
            step_id="3.1",
            raw_row="| 3.1 | 执行记录 | TC-LINK 通过 | 五、2 |",
            what_to_do="执行记录",
            acceptance="TC-LINK 通过",
            spec_section="五、2",
            case_groups=("TC-LINK",),
        )
        p_plan = build_gen_plan_prompt(
            repo_root=self.repo_root,
            run_id="r1",
            step_slug_val="3.1",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            allow_paths=(),
            dry_run=False,
        )
        p_impl = build_gen_impl_prompt(
            repo_root=self.repo_root,
            run_id="r1",
            step_slug_val="3.1",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            approved_plan_path=self.tmp_root / "plan.md",
            approved_review_path=self.tmp_root / "rev.md",
            allow_paths=(),
        )
        p_verify = build_verify_impl_prompt(
            repo_root=self.repo_root,
            verify_wt=self.tmp_root,
            run_id="r1",
            step_slug_val="3.1",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            base_main_sha="a" * 64,
            suite_sha="b" * 64,
            approved_plan_path=self.tmp_root / "plan.md",
            approved_review_path=self.tmp_root / "rev.md",
            impl_report_paths=(),
            suite_summary_path=self.tmp_root / "suite.json",
            verify_round=0,
            has_new_migrations=False,
            allow_paths=(),
        )
        for rendered in (p_plan, p_impl, p_verify):
            self.assertIn("硬性红线由实施模板统一注入", rendered)
            self.assertIn("不必重复禁止事项", rendered)

        # 反例：若模型实际私自建单/改单（requirement 表变化）或重启 8080（PID 变化），行为护栏依然拦截
        snap_before = {
            "database": "baton",
            "tables": {"requirement": {"count": 127, "checksum": "1001"}},
            "flyway_last": {"version": "6", "success": "1"},
        }
        snap_after_req_write = {
            "database": "baton",
            "tables": {"requirement": {"count": 128, "checksum": "2002"}},
            "flyway_last": {"version": "6", "success": "1"},
        }
        with self.assertRaises(PipelineHaltError) as c_db:
            verify_db_snapshot_unchanged(snap_before, snap_after_req_write)
        self.assertEqual(c_db.exception.code, "DB_SNAPSHOT_CHANGED")

        with self.assertRaises(PipelineHaltError) as c_pid:
            verify_java_listeners_guard({22222: [8080]}, port_8080=8080, expected_pid=15755)
        self.assertEqual(c_pid.exception.code, "PORT_8080_PID_CHANGED")

    def test_real_rc3_quota_exhausted_falls_back_to_carbon_and_remembers_in_process(self):
        real_quota_err = (
            "error: Third-party quota reached. Please switch to Gemini models or upgrade your subscription to increase your limits. Resets in 71h33m19s.\n"
            'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): Third-party quota reached. Please switch to Gemini models or upgrade your subscription to increase your limits. Resets in 71h33m19s.","status":"RESOURCE_EXHAUSTED","error_code":429,"code_kind":"http","retryable":true,"error_id":"0e64570f-7a50-4e70-8a5f-9ce33165d0a0-1"}\n'
        )
        real_quota_out = {
            "conversation_id": "17ad1440-7de6-434f-875a-d76b2806a664",
            "status": "ERROR",
            "response": "",
            "error": "Third-party quota reached. Please switch to Gemini models or upgrade your subscription to increase your limits. Resets in 71h33m19s.",
            "duration_seconds": 0,
            "num_turns": 1,
            "finished_reason": "error",
        }
        prepared = []
        self._write_fake_calls([
            {"mode": "custom", "exit_code": 3, "envelope": real_quota_out, "stderr": real_quota_err},
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "carbon-fallback-1",
                    "status": "SUCCESS",
                    "response": "carbon ok 1",
                },
            },
        ])
        prefix1 = self.tmp_root / "out" / "q1"
        res1 = self.runner.run(
            prompt_text="review plan r3",
            model="claude-opus-5-5-high",
            fallback_model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=prefix1,
            timeout_sec=30,
            can_retry_fn=lambda: True,
            prepare_retry_fn=lambda: prepared.append("prepared"),
        )
        self.assertEqual(res1.actual_model, "gemini-4-carbon-high")
        self.assertEqual(res1.fallback_from, "claude-opus-5-5-high")
        self.assertEqual(res1.attempt, 1)
        self.assertEqual(res1.conversation_id, "carbon-fallback-1")
        self.assertEqual(prepared, ["prepared"])
        self.assertIn("claude-opus-5-5-high", self.runner._quota_exhausted_models)

        # 核对主模型失败文件已保存为 .quota-primary.{out.json,err.log,meta.json}，且 meta 精确区分 quota_exhausted 与 timed_out
        qp_meta_path = self.tmp_root / "out" / "q1.quota-primary.meta.json"
        self.assertTrue((self.tmp_root / "out" / "q1.quota-primary.out.json").is_file())
        self.assertTrue((self.tmp_root / "out" / "q1.quota-primary.err.log").is_file())
        self.assertTrue(qp_meta_path.is_file())
        qp_meta = json.loads(qp_meta_path.read_text(encoding="utf-8"))
        self.assertEqual(qp_meta["model"], "claude-opus-5-5-high")
        self.assertEqual(qp_meta["exit_code"], 3)
        self.assertTrue(qp_meta["quota_exhausted"])
        self.assertFalse(qp_meta["timed_out"])

        rec1 = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(rec1), 2)
        self.assertIn("claude-opus-5-5-high", rec1[0]["argv"])
        self.assertIn("gemini-4-carbon-high", rec1[1]["argv"])

        # 同一进程后续调用直接走 fallback_model，不再重复撞 429
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "carbon-direct-2",
                    "status": "SUCCESS",
                    "response": "carbon ok 2",
                },
            }
        ])
        res2 = self.runner.run(
            prompt_text="gen impl prompt",
            model="claude-opus-5-5-high",
            fallback_model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=self.tmp_root / "out" / "q2",
            timeout_sec=30,
        )
        self.assertEqual(res2.actual_model, "gemini-4-carbon-high")
        self.assertEqual(res2.fallback_from, "claude-opus-5-5-high")
        rec2 = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(rec2), 1)
        self.assertIn("gemini-4-carbon-high", rec2[0]["argv"])

        # 新建 AgyRunner 实例（模拟新进程重启或新 --resume）：集合为空，仍先探一次主模型，额度恢复后自动用回 Opus
        fresh_runner = AgyRunner(self.cfg)
        self.assertEqual(len(fresh_runner._quota_exhausted_models), 0)
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "opus-recovered",
                    "status": "SUCCESS",
                    "response": "opus back",
                },
            }
        ])
        res3 = fresh_runner.run(
            prompt_text="verify impl",
            model="claude-opus-5-5-high",
            fallback_model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=self.tmp_root / "out" / "q3",
            timeout_sec=30,
        )
        self.assertEqual(res3.actual_model, "claude-opus-5-5-high")
        self.assertIsNone(res3.fallback_from)

    def test_real_5h_usage_limit_falls_back_to_carbon(self):
        # 2026-12-20 运行 20261220-214440 实测：agy 1.6.1 在 Opus 5 小时用量上限时改用 "usage limit" 的说法，不含 "quota"
        limit_text = (
            "5-hour third-party usage limit reached. Switch to Gemini models or wait for your limit to reset. Resets in 41m23s."
        )
        limit_err = (
            f"error: {limit_text}\n"
            'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): ' + limit_text
            + '","status":"RESOURCE_EXHAUSTED","error_code":429,"code_kind":"http","retryable":true}\n'
        )
        limit_out = {
            "conversation_id": "usage-limit-1",
            "status": "ERROR",
            "response": "",
            "error": limit_text,
            "duration_seconds": 0,
            "num_turns": 1,
            "finished_reason": "error",
        }
        runner = AgyRunner(self.cfg)
        self._write_fake_calls([
            {"mode": "custom", "exit_code": 3, "envelope": limit_out, "stderr": limit_err},
            {
                "mode": "ok",
                "envelope": {"conversation_id": "carbon-after-limit", "status": "SUCCESS", "response": "carbon ok"},
            },
        ])
        res = runner.run(
            prompt_text="review plan r3",
            model="claude-opus-5-5-high",
            fallback_model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=self.tmp_root / "out" / "limit5h",
            timeout_sec=30,
            can_retry_fn=lambda: True,
        )
        self.assertEqual(res.actual_model, "gemini-4-carbon-high")
        self.assertEqual(res.fallback_from, "claude-opus-5-5-high")
        self.assertIn("claude-opus-5-5-high", runner._quota_exhausted_models)
        meta = json.loads((self.tmp_root / "out" / "limit5h.quota-primary.meta.json").read_text(encoding="utf-8"))
        self.assertTrue(meta["quota_exhausted"])
        self.assertFalse(meta["timed_out"])

    def test_usage_limit_whitelist_each_source_alone_and_near_misses(self):
        limit_text = "5-hour third-party usage limit reached. Switch to Gemini models or wait for your limit to reset."
        agy_only = _parse_agy_error_objects(
            'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): ' + limit_text
            + '","status":"RESOURCE_EXHAUSTED","error_code":429}\n'
        )
        self.assertTrue(_is_quota_exhausted_by_whitelist(None, agy_only))
        self.assertTrue(_is_quota_exhausted_by_whitelist({"status": "ERROR", "error": limit_text}, []))
        # 认不出的一律不算额度耗尽：同一说法但不是 429/RESOURCE_EXHAUSTED、信封不是 ERROR、或只说 "limit reached"
        not_429 = _parse_agy_error_objects(
            'AGY_ERROR: {"short_error":"' + limit_text + '","status":"UNAVAILABLE","error_code":503}\n'
        )
        self.assertFalse(_is_quota_exhausted_by_whitelist(None, not_429))
        self.assertFalse(_is_quota_exhausted_by_whitelist({"status": "SUCCESS", "error": limit_text}, []))
        rate_only = _parse_agy_error_objects(
            'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): Rate limit reached","status":"RESOURCE_EXHAUSTED","error_code":429}\n'
        )
        self.assertFalse(_is_quota_exhausted_by_whitelist({"status": "ERROR", "error": "Rate limit reached"}, rate_only))

    def test_quota_primary_archiving_never_overwrites_existing_files_and_envelope_only_quota(self):
        # 预置 .quota-primary.out.json，且测试仅 out_path JSON 命中额度白名单（无 AGY_ERROR 行）时递增保存为 .quota-primary2.*
        out_dir = self.tmp_root / "out_no_overwrite"
        out_dir.mkdir(parents=True, exist_ok=True)
        preexisting = out_dir / "q_inc.quota-primary.out.json"
        preexisting.write_text('{"sentinel":"KEEP_ME"}\n', encoding="utf-8")

        runner = AgyRunner(self.cfg)
        self._write_fake_calls([
            {
                "mode": "custom",
                "exit_code": 3,
                "envelope": {
                    "conversation_id": "env-only-quota",
                    "status": "ERROR",
                    "response": "",
                    "error": "RESOURCE_EXHAUSTED: Monthly model quota exceeded",
                },
                "stderr": "error: quota exceeded\n",
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "fb-ok",
                    "status": "SUCCESS",
                    "response": "ok",
                },
            },
        ])
        res = runner.run(
            prompt_text="test non overwrite",
            model="claude-opus-5-5-high",
            fallback_model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=out_dir / "q_inc",
            timeout_sec=30,
        )
        self.assertEqual(res.actual_model, "gemini-4-carbon-high")
        self.assertEqual(preexisting.read_text(encoding="utf-8"), '{"sentinel":"KEEP_ME"}\n')
        self.assertTrue((out_dir / "q_inc.quota-primary2.out.json").is_file())
        self.assertTrue((out_dir / "q_inc.quota-primary2.err.log").is_file())
        self.assertTrue((out_dir / "q_inc.quota-primary2.meta.json").is_file())

    def test_real_rc3_print_timeout_and_non_quota_errors_never_misclassify_or_switch_model(self):
        # 1. 真实 3.0 试运行 rc=3 print_timeout 样本：不得误切备用模型
        real_timeout_err = (
            "[agy] print timeout after 25m0s with turn in progress; returning partial output\n"
            "error: print timeout after 25m0s with the turn still in progress; the response is partial\n"
            'AGY_ERROR: {"short_error":"print timeout after 25m0s with the turn still in progress; the response is partial","status":"DEADLINE_EXCEEDED","retryable":false,"reason":"print_timeout"}\n'
        )
        real_timeout_out = {
            "conversation_id": "ee8b8273-c992-4b9a-a8b3-cc000bfb3a6d",
            "status": "ERROR",
            "response": "",
            "error": "print timeout after 25m0s with the turn still in progress; the response is partial",
            "duration_seconds": 774.257252,
            "num_turns": 1,
            "finished_reason": "print_timeout",
        }
        runner = AgyRunner(self.cfg)
        self._write_fake_calls([
            {"mode": "custom", "exit_code": 3, "envelope": real_timeout_out, "stderr": real_timeout_err},
            {"mode": "custom", "exit_code": 3, "envelope": real_timeout_out, "stderr": real_timeout_err},
        ])
        with self.assertRaises(PipelineHaltError) as ctx_to:
            runner.run(
                prompt_text="timeout test",
                model="claude-opus-5-5-high",
                fallback_model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "to_real",
                timeout_sec=30,
                can_retry_fn=lambda: True,
            )
        self.assertEqual(ctx_to.exception.category, 5)
        self.assertEqual(ctx_to.exception.code, "AGY_CALL_FAILED_AFTER_RETRY")
        self.assertIn("--print-timeout", ctx_to.exception.detail)
        self.assertEqual(len(runner._quota_exhausted_models), 0)
        rec_to = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(rec_to), 2)
        self.assertIn("claude-opus-5-5-high", rec_to[0]["argv"])
        self.assertIn("claude-opus-5-5-high", rec_to[1]["argv"])
        to_meta = json.loads((self.tmp_root / "out" / "to_real.meta.json").read_text(encoding="utf-8"))
        self.assertTrue(to_meta["timed_out"])
        self.assertFalse(to_meta["quota_exhausted"])

        # 2. rc=3 但属于明确的非超时、非额度错误（如 401 UNAUTHENTICATED，或无 quota 字样的瞬时 429 QPS 限流）：
        #    既不切备用模型，也不误写成 --print-timeout，而是保留真实 short_error
        auth_err = 'AGY_ERROR: {"short_error":"UNAUTHENTICATED (code 401): Login token expired","status":"UNAUTHENTICATED","error_code":401}\n'
        auth_out = {"status": "ERROR", "response": "", "error": "Login token expired", "finished_reason": "error"}
        self._write_fake_calls([
            {"mode": "custom", "exit_code": 3, "envelope": auth_out, "stderr": auth_err},
            {"mode": "custom", "exit_code": 3, "envelope": auth_out, "stderr": auth_err},
        ])
        with self.assertRaises(PipelineHaltError) as ctx_auth:
            runner.run(
                prompt_text="auth err test",
                model="claude-opus-5-5-high",
                fallback_model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "auth_rc3",
                timeout_sec=30,
                can_retry_fn=lambda: True,
            )
        self.assertEqual(ctx_auth.exception.category, 5)
        self.assertNotIn("--print-timeout", ctx_auth.exception.detail)
        self.assertIn("UNAUTHENTICATED (code 401): Login token expired", ctx_auth.exception.detail)
        self.assertEqual(len(runner._quota_exhausted_models), 0)
        auth_meta = json.loads((self.tmp_root / "out" / "auth_rc3.meta.json").read_text(encoding="utf-8"))
        self.assertFalse(auth_meta["timed_out"])
        self.assertFalse(auth_meta["quota_exhausted"])

        qps_429_err = 'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): Too many requests per second","status":"RESOURCE_EXHAUSTED","error_code":429}\n'
        qps_429_out = {"status": "ERROR", "response": "", "error": "Too many requests per second", "finished_reason": "error"}
        self._write_fake_calls([
            {"mode": "custom", "exit_code": 3, "envelope": qps_429_out, "stderr": qps_429_err},
            {"mode": "custom", "exit_code": 3, "envelope": qps_429_out, "stderr": qps_429_err},
        ])
        with self.assertRaises(PipelineHaltError) as ctx_qps:
            runner.run(
                prompt_text="qps 429 test",
                model="claude-opus-5-5-high",
                fallback_model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "qps_rc3",
                timeout_sec=30,
                can_retry_fn=lambda: True,
            )
        self.assertEqual(ctx_qps.exception.category, 5)
        self.assertEqual(len(runner._quota_exhausted_models), 0)
        self.assertNotIn("--print-timeout", ctx_qps.exception.detail)

    def test_quota_fallback_dirty_state_halts_and_fallback_gets_full_retry_budget(self):
        quota_call = {
            "mode": "custom",
            "exit_code": 3,
            "envelope": {"status": "ERROR", "response": "", "error": "Third-party quota reached."},
            "stderr": 'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): Third-party quota reached.","status":"RESOURCE_EXHAUSTED","error_code":429}\n',
        }

        # 1. 反例：can_retry_fn=False 时命中额度耗尽也立即抛第 7 类 DIRTY_STATE_NO_RETRY，不回退调用备用模型
        dirty_runner = AgyRunner(self.cfg)
        self._write_fake_calls([quota_call, {"mode": "ok"}])
        with self.assertRaises(PipelineHaltError) as ctx_dirty:
            dirty_runner.run(
                prompt_text="dirty quota",
                model="claude-opus-5-5-high",
                fallback_model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "q_dirty",
                timeout_sec=30,
                can_retry_fn=lambda: False,
            )
        self.assertEqual(ctx_dirty.exception.category, 7)
        self.assertEqual(ctx_dirty.exception.code, "DIRTY_STATE_NO_RETRY")
        self.assertEqual(len(dirty_runner._quota_exhausted_models), 0)
        rec_dirty = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(rec_dirty), 1)

        # 2. 正例：回退到备用模型后，备用模型第 1 次失败、第 2 次重试成功（享有完整常规重试预算）
        retry_runner = AgyRunner(self.cfg)
        self._write_fake_calls([
            quota_call,
            {"mode": "exit_1", "stderr": "transient network glitch\n"},
            {
                "mode": "ok",
                "envelope": {"conversation_id": "fb-retry-ok", "status": "SUCCESS", "response": "recovered on attempt 2"},
            },
        ])
        res_ok = retry_runner.run(
            prompt_text="fallback retry ok",
            model="claude-opus-5-5-high",
            fallback_model="gemini-4-carbon-high",
            cwd=self.tmp_root,
            artifact_prefix=self.tmp_root / "out" / "q_fb_retry",
            timeout_sec=30,
            can_retry_fn=lambda: True,
        )
        self.assertEqual(res_ok.actual_model, "gemini-4-carbon-high")
        self.assertEqual(res_ok.fallback_from, "claude-opus-5-5-high")
        self.assertEqual(res_ok.attempt, 2)
        self.assertTrue((self.tmp_root / "out" / "q_fb_retry.quota-primary.out.json").is_file())
        self.assertTrue((self.tmp_root / "out" / "q_fb_retry.attempt1.meta.json").is_file())
        rec_retry = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(rec_retry), 3)
        self.assertIn("claude-opus-5-5-high", rec_retry[0]["argv"])
        self.assertIn("gemini-4-carbon-high", rec_retry[1]["argv"])
        self.assertIn("gemini-4-carbon-high", rec_retry[2]["argv"])

        # 3. 反例：回退到备用模型后，备用模型连续 2 次失败 -> 按第 5 类 AGY_CALL_FAILED_AFTER_RETRY 停机
        fail_runner = AgyRunner(self.cfg)
        self._write_fake_calls([
            quota_call,
            {"mode": "exit_1", "stderr": "carbon fail 1\n"},
            {"mode": "exit_1", "stderr": "carbon fail 2\n"},
            {"mode": "ok"},
        ])
        with self.assertRaises(PipelineHaltError) as ctx_fb_fail:
            fail_runner.run(
                prompt_text="fallback double fail",
                model="claude-opus-5-5-high",
                fallback_model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=self.tmp_root / "out" / "q_fb_fail",
                timeout_sec=30,
                can_retry_fn=lambda: True,
            )
        self.assertEqual(ctx_fb_fail.exception.category, 5)
        self.assertEqual(ctx_fb_fail.exception.code, "AGY_CALL_FAILED_AFTER_RETRY")
        self.assertIn("carbon fail 2", ctx_fb_fail.exception.detail)
        rec_fb_fail = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(rec_fb_fail), 3)

    def test_transient_network_eof_uses_staged_delayed_retries_and_preserves_each_attempt(self):
        """DEC-20261231-01：真实 loadCodeAssist / streamGenerateContent EOF 等瞬时网络故障按多级退避延迟重试（最多 5 次）。"""
        stream_eof_err = (
            "error: There was a network issue connecting to the server, please try again.\n"
            'AGY_ERROR: {"short_error":"agent executor error: generating and executing: request failed: '
            'Post \\"https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse\\": EOF",'
            '"status":"UNKNOWN","error_code":2,"code_kind":"grpc","retryable":true}\n'
        )
        elig_eof_err = (
            'error: Eligibility check failed: Post "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist": EOF\n'
        )
        oauth_eof_err = (
            'error: Post "https://oauth2.googleapis.com/token": EOF\n'
        )
        prod_cfg = PipelineConfig(
            repo_root=self.repo_root,
            runs_root=self.tmp_root / "runs",
            agy_bin=str(FAKE_AGY_PATH),
            hard_timeout_grace_sec=1,
            enable_osascript=False,
        )
        net_runner = AgyRunner(prod_cfg)

        # 1. 正例：前 4 次连续瞬时网络失败（stream EOF -> loadCodeAssist EOF -> oauth EOF -> 503 UNAVAILABLE），第 5 次（第 4 次延迟重试）恢复成功
        sleeps = []
        retry_logs = []
        self._write_fake_calls([
            {"mode": "custom", "exit_code": 3, "envelope": {"status": "ERROR", "response": "", "error": "EOF"}, "stderr": stream_eof_err},
            {"mode": "exit_1", "stderr": elig_eof_err},
            {"mode": "exit_1", "stderr": oauth_eof_err},
            {
                "mode": "custom",
                "exit_code": 3,
                "envelope": {"status": "ERROR", "response": "", "error": "Service Unavailable"},
                "stderr": 'AGY_ERROR: {"short_error":"503 Service Unavailable","status":"UNAVAILABLE","error_code":503,"code_kind":"http"}\n',
            },
            {"mode": "ok", "envelope": {"conversation_id": "net-recovered-5", "status": "SUCCESS", "response": "ok"}},
        ])
        prefix_ok = self.tmp_root / "out" / "net_ok"
        with mock.patch.object(net_runner, "_sleep_before_retry", side_effect=lambda s: sleeps.append(s)):
            res_ok = net_runner.run(
                prompt_text="impl s4",
                model="gemini-4-carbon-high",
                cwd=self.tmp_root,
                artifact_prefix=prefix_ok,
                timeout_sec=30,
                can_retry_fn=lambda: True,
                on_retry_log_fn=lambda msg: retry_logs.append(msg),
            )
        self.assertEqual(res_ok.attempt, 5)
        self.assertEqual(res_ok.conversation_id, "net-recovered-5")
        self.assertEqual(sleeps, [30.0, 60.0, 90.0, 120.0])
        self.assertEqual(len(retry_logs), 4)
        for idx in (1, 2, 3, 4):
            meta_i = json.loads((self.tmp_root / "out" / f"net_ok.attempt{idx}.meta.json").read_text(encoding="utf-8"))
            self.assertEqual(meta_i["attempt"], idx)
            self.assertTrue(meta_i["transient_network"])

        # 2. 反例：连续 1 + 5 = 6 次瞬时网络失败 -> 完整等待 (30, 60, 90, 120, 180) 后抛第 5 类 AGY_CALL_FAILED_AFTER_RETRY
        exhaust_sleeps = []
        self._write_fake_calls([{"mode": "exit_1", "stderr": elig_eof_err} for _ in range(6)])
        with mock.patch.object(net_runner, "_sleep_before_retry", side_effect=lambda s: exhaust_sleeps.append(s)):
            with self.assertRaises(PipelineHaltError) as ctx_ex:
                net_runner.run(
                    prompt_text="impl s4 exhaust",
                    model="gemini-4-carbon-high",
                    cwd=self.tmp_root,
                    artifact_prefix=self.tmp_root / "out" / "net_exhaust",
                    timeout_sec=30,
                    can_retry_fn=lambda: True,
                )
        self.assertEqual(ctx_ex.exception.category, 5)
        self.assertEqual(ctx_ex.exception.code, "AGY_CALL_FAILED_AFTER_RETRY")
        self.assertIn("agy 调用重试 5 次后仍失败", ctx_ex.exception.detail)
        self.assertEqual(exhaust_sleeps, [30.0, 60.0, 90.0, 120.0, 180.0])

        # 3. 反例：第 2 次重试前现场已脏（can_retry_fn=False）-> 立即抛第 7 类 DIRTY_STATE_NO_RETRY，不盲目重跑
        dirty_state = {"clean": True}

        def _become_dirty_after_first_retry():
            val = dirty_state["clean"]
            dirty_state["clean"] = False
            return val

        self._write_fake_calls([
            {"mode": "exit_1", "stderr": elig_eof_err},
            {"mode": "exit_1", "stderr": oauth_eof_err},
            {"mode": "ok"},
        ])
        with mock.patch.object(net_runner, "_sleep_before_retry", side_effect=lambda _s: None):
            with self.assertRaises(PipelineHaltError) as ctx_dirty:
                net_runner.run(
                    prompt_text="dirty mid retry",
                    model="gemini-4-carbon-high",
                    cwd=self.tmp_root,
                    artifact_prefix=self.tmp_root / "out" / "net_dirty",
                    timeout_sec=30,
                    can_retry_fn=_become_dirty_after_first_retry,
                )
        self.assertEqual(ctx_dirty.exception.category, 7)
        self.assertEqual(ctx_dirty.exception.code, "DIRTY_STATE_NO_RETRY")

    def test_build_review_plan_prompt_includes_base_main_sha_fast_forward_instruction(self):
        step_info = PlanStepInfo(
            step_id="2.11",
            raw_row="| 2.11 | 页面体验修正 | 冒烟测试全部通过 | — |",
            what_to_do="页面体验修正",
            acceptance="冒烟测试全部通过",
            spec_section="—",
            case_groups=(),
        )
        base_sha = "f" * 64
        p_rev = build_review_plan_prompt(
            repo_root=self.repo_root,
            run_id="20261216-225324",
            step_slug_val="2.11",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_path=self.tmp_root / "01-plan-prompt.md",
            draft_plan_path=self.tmp_root / "02-plan-r3.md",
            plan_round=3,
            allow_paths=(),
            base_main_sha=base_sha,
        )
        self.assertIn(base_sha, p_rev)
        self.assertIn("git merge-base --is-ancestor", p_rev)
        self.assertIn("不得仅因方案记录的旧基线 SHA 与当前 `HEAD` 不同", p_rev)
        # 不给上一轮材料时（第 1 轮），没有复审一节
        self.assertNotIn("上轮阻塞项落实情况", p_rev)

    def test_review_round2_prompt_requires_recheck_of_previous_blockers_and_diff(self):
        step_info = PlanStepInfo(
            step_id="P.1a",
            raw_row="| P.1a | 交付说明核对程序 | mvn test 通过 | — |",
            what_to_do="交付说明核对程序",
            acceptance="mvn test 通过",
            spec_section="—",
            case_groups=(),
        )
        prev_plan = self.tmp_root / "02-plan-r1.md"
        prev_review = self.tmp_root / "03-review-plan-r1.md"
        p_rev = build_review_plan_prompt(
            repo_root=self.repo_root,
            run_id="20261221-090000",
            step_slug_val="P.1a",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_path=self.tmp_root / "01-plan-prompt.md",
            draft_plan_path=self.tmp_root / "02-plan-r2.md",
            plan_round=2,
            allow_paths=(),
            base_main_sha="e" * 64,
            prev_plan_path=prev_plan,
            prev_review_path=prev_review,
            prev_round=1,
        )
        self.assertIn(f"- 上一版方案（第 `1` 版）：`{prev_plan}`", p_rev)
        self.assertIn(f"- 上一轮审查意见（第 `1` 轮）：`{prev_review}`", p_rev)
        self.assertIn("上轮阻塞项落实情况", p_rev)
        self.assertIn("diff -u", p_rev)
        self.assertIn("没有改动的部分也不放过", p_rev)
        self.assertIn("/tmp/baton-review-20261221-090000-P.1a/", p_rev)
        # 复审一节排在通用审查要求之前
        self.assertLess(p_rev.index("上轮阻塞项落实情况"), p_rev.index("## 审查与结构化输出要求"))

    def test_plan_prompts_forbid_line_number_references(self):
        """DEC-20261221-03：方案不写行号；生成方案提示词不要求行号；审查对行号判阻塞，改动清单引述旧写法除外。"""
        step_info = PlanStepInfo(
            step_id="P.1a",
            raw_row="| P.1a | 交付说明核对程序 | mvn test 通过 | — |",
            what_to_do="交付说明核对程序",
            acceptance="mvn test 通过",
            spec_section="—",
            case_groups=(),
        )
        p_gen = build_gen_plan_prompt(
            repo_root=self.repo_root, run_id="r1", step_slug_val="P.1a", spec_rel="docs/spec.md",
            plan_rel="docs/plan.md", step_info=step_info, allow_paths=(), dry_run=False,
        )
        self.assertIn("不要求实施者在方案中写行号或带行号的链接", p_gen)
        for rnd, prev in ((1, None), (2, self.tmp_root / "02-plan-r1.md")):
            p_draft = build_draft_plan_prompt(
                repo_root=self.repo_root, worktree_dir=self.tmp_root, spec_rel="docs/spec.md", plan_rel="docs/plan.md",
                step_info=step_info, plan_prompt_md="请在第一章写明路径与行号。", plan_round=rnd,
                prev_review_md="REV" if prev else None, prev_review_round=1 if prev else None,
                prev_plan_path=prev, prev_plan_round=1 if prev else None, allow_paths=(), dry_run=False,
            )
            self.assertIn("**不写行号，也不写带行号的链接**", p_draft)
            self.assertIn("方案提示词若要求写行号，以本条为准", p_draft)
            self.assertIn("只有“本版改动清单”引述被删去的旧写法时例外", p_draft)
            # 规则在硬性红线里，排在方案提示词正文之前
            self.assertLess(p_draft.index("不写行号"), p_draft.index("请在第一章写明路径与行号。"))
        p_rev = build_review_plan_prompt(
            repo_root=self.repo_root, run_id="r1", step_slug_val="P.1a", spec_rel="docs/spec.md", plan_rel="docs/plan.md",
            step_info=step_info, plan_prompt_path=self.tmp_root / "01-plan-prompt.md",
            draft_plan_path=self.tmp_root / "02-plan-r1.md", plan_round=1, allow_paths=(), base_main_sha="f" * 64,
        )
        self.assertIn("出现行号或带行号的链接（如 `#L12-L30`）的，判为阻塞", p_rev)
        self.assertIn("“本版改动清单”引述被删去的旧写法时除外", p_rev)
        self.assertIn("只核对所引文件、符号或章节确实存在", p_rev)

    def test_draft_round2_prompt_revises_previous_plan_with_change_list(self):
        step_info = PlanStepInfo(
            step_id="P.1a",
            raw_row="| P.1a | 交付说明核对程序 | mvn test 通过 | — |",
            what_to_do="交付说明核对程序",
            acceptance="mvn test 通过",
            spec_section="—",
            case_groups=(),
        )
        common = dict(
            repo_root=self.repo_root,
            worktree_dir=self.tmp_root,
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_md="方案任务",
            allow_paths=(),
            dry_run=False,
        )
        p1 = build_draft_plan_prompt(plan_round=1, prev_review_md=None, **common)
        self.assertNotIn("上一版方案", p1)
        self.assertNotIn("## 本版改动清单", p1)
        prev_plan = self.tmp_root / "02-plan-r1.md"
        p2 = build_draft_plan_prompt(
            plan_round=2,
            prev_review_md="REVIEW_R1_TEXT",
            prev_review_round=1,
            prev_plan_path=prev_plan,
            prev_plan_round=1,
            **common,
        )
        self.assertIn(f"## 上一版方案（第 1 版）：`{prev_plan}`", p2)
        self.assertIn("原样保留", p2)
        self.assertIn("## 本版改动清单", p2)
        self.assertIn("存为第 2 版", p2)
        self.assertIn("REVIEW_R1_TEXT", p2)
        self.assertLess(p2.index("上一版方案"), p2.index("REVIEW_R1_TEXT"))

    def test_plan_anti_churn_selfcheck_r6_subgoal_and_changelist_calibration(self):
        """DEC-20261228-01：/tmp 落盘机械自检、跨子目标 R6 标准验证口径、改动清单阻塞边界校准与首轮全章穷尽审查。"""
        step_info = PlanStepInfo(
            step_id="5.1",
            raw_row="| 5.1 | 执行器骨架 | TC-RUN 中执行器的用例通过 | 五、4 |",
            what_to_do="执行器骨架",
            acceptance="TC-RUN 中执行器的用例通过",
            spec_section="五、4",
            case_groups=("TC-RUN",),
        )
        p_gen = build_gen_plan_prompt(
            repo_root=self.repo_root,
            run_id="20261228-010000",
            step_slug_val="5.1",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            allow_paths=(),
            dry_run=False,
        )
        self.assertIn("reference_*.py", p_gen)
        self.assertIn("!RealRepositoryDeliveryTest,!ProgressControllerTests", p_gen)

        p_draft_r1 = build_draft_plan_prompt(
            repo_root=self.repo_root,
            worktree_dir=self.tmp_root,
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_md="任务正文",
            plan_round=1,
            prev_review_md=None,
            allow_paths=(),
            dry_run=False,
            run_id="20261228-010000",
            step_slug_val="5.1",
        )
        self.assertIn("/tmp/baton-draft-20261228-010000-5.1/plan-draft.md", p_draft_r1)
        self.assertIn("参考实现逐函数对齐", p_draft_r1)
        self.assertIn("grep", p_draft_r1)
        self.assertIn("!RealRepositoryDeliveryTest,!ProgressControllerTests", p_draft_r1)
        self.assertNotIn("## 本版改动清单", p_draft_r1)

        prev_plan = self.tmp_root / "02-plan-r1.md"
        p_draft_r2 = build_draft_plan_prompt(
            repo_root=self.repo_root,
            worktree_dir=self.tmp_root,
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_md="任务正文",
            plan_round=2,
            prev_review_md="R1_REVIEW",
            prev_review_round=1,
            prev_plan_path=prev_plan,
            prev_plan_round=1,
            allow_paths=(),
            dry_run=False,
            run_id="20261228-010000",
            step_slug_val="5.1",
        )
        self.assertIn(f"diff -u {prev_plan} /tmp/baton-draft-20261228-010000-5.1/plan-draft.md", p_draft_r2)

        p_rev_r2 = build_review_plan_prompt(
            repo_root=self.repo_root,
            run_id="20261228-010000",
            step_slug_val="5.1",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_path=self.tmp_root / "01-plan-prompt.md",
            draft_plan_path=self.tmp_root / "02-plan-r2.md",
            plan_round=2,
            allow_paths=(),
            base_main_sha="a" * 64,
            prev_plan_path=prev_plan,
            prev_review_path=self.tmp_root / "03-review-plan-r1.md",
            prev_round=1,
        )
        self.assertIn("全章一次性穷尽核查", p_rev_r2)
        self.assertIn("ProgressControllerTests", p_rev_r2)
        self.assertIn("追述更早历史版次时的旧文字引述或措辞有细微出入，列为 `NON_BLOCKING`", p_rev_r2)

        from auto_pipeline.prompts import build_gen_impl_prompt
        p_gen_impl = build_gen_impl_prompt(
            repo_root=self.repo_root,
            run_id="20261228-010000",
            step_slug_val="5.1",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            approved_plan_path=self.tmp_root / "02-plan-r2.md",
            approved_review_path=self.tmp_root / "03-review-plan-r2.md",
            allow_paths=(),
        )
        self.assertIn("!RealRepositoryDeliveryTest,!ProgressControllerTests", p_gen_impl)

    def test_values_driven_autonomy_restricts_escalate_user_to_hard_blockers(self):
        """DEC-20261229-02：仅三类真硬阻断允许 ESCALATE_USER；常规设计/产品取舍按项目价值观与五项工程价值观自主裁决。"""
        step_info = PlanStepInfo(
            step_id="6.0",
            raw_row="| 6.0 | 阶段 6 测试用例设计与评审 | TC-RUN 新增用例通过 | 五、4–16、六 |",
            what_to_do="阶段 6 测试用例设计与评审",
            acceptance="TC-RUN 新增用例通过",
            spec_section="五、4–16、六",
            case_groups=("TC-RUN",),
        )
        p_gen = build_gen_plan_prompt(
            repo_root=self.repo_root,
            run_id="20261229-223000",
            step_slug_val="6.0",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            allow_paths=("docs/tests/**", "server/src/test/resources/lang/TC-RUN-*.json"),
            dry_run=False,
        )
        self.assertIn("DEC-20261229-02", p_gen)
        self.assertIn("严禁置 `needs_product_decision=true` 或输出 `ESCALATE_USER`", p_gen)
        for value_kw in (
            "可靠（有界终止与无活锁/死锁）",
            "可信（三值认识论保真与防静默污染）",
            "显式状态门卫（非法状态不可表达与防并发覆盖）",
            "确定与正交（机械确定性优先、局部性与单一机制复用）",
            "可维护（单一真源与同构架构延续）",
        ):
            self.assertIn(value_kw, p_gen)
        self.assertIn("100% 回归兼容", p_gen)

        p_draft = build_draft_plan_prompt(
            repo_root=self.repo_root,
            worktree_dir=self.tmp_root,
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_md="任务正文",
            plan_round=1,
            prev_review_md=None,
            allow_paths=("docs/tests/**",),
            dry_run=False,
            run_id="20261229-223000",
            step_slug_val="6.0",
        )
        self.assertIn("100% 回归兼容", p_draft)

        p_rev = build_review_plan_prompt(
            repo_root=self.repo_root,
            run_id="20261229-223000",
            step_slug_val="6.0",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            plan_prompt_path=self.tmp_root / "01-plan-prompt.md",
            draft_plan_path=self.tmp_root / "02-plan-r1.md",
            plan_round=1,
            allow_paths=("docs/tests/**",),
            base_main_sha="a" * 64,
        )
        self.assertIn("DEC-20261229-02", p_rev)
        self.assertIn("严禁以“存在另一种可行做法需用户拍板”为由判 `ESCALATE_USER`", p_rev)
        self.assertNotIn("或存在两种做法都说得通的产品取舍（置 `needs_product_decision=true`），输出 `verdict=\"ESCALATE_USER\"`", p_rev)

        p_gen_impl = build_gen_impl_prompt(
            repo_root=self.repo_root,
            run_id="20261229-223000",
            step_slug_val="6.0",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            approved_plan_path=self.tmp_root / "02-plan-r1.md",
            approved_review_path=self.tmp_root / "03-review-plan-r1.md",
            allow_paths=("docs/tests/**",),
        )
        self.assertIn("DEC-20261229-02", p_gen_impl)

        p_verify = build_verify_impl_prompt(
            repo_root=self.repo_root,
            verify_wt=self.tmp_root,
            run_id="20261229-223000",
            step_slug_val="6.0",
            spec_rel="docs/spec.md",
            plan_rel="docs/plan.md",
            step_info=step_info,
            base_main_sha="a" * 64,
            suite_sha="b" * 64,
            approved_plan_path=self.tmp_root / "02-plan-r1.md",
            approved_review_path=self.tmp_root / "03-review-plan-r1.md",
            impl_report_paths=(),
            suite_summary_path=self.tmp_root / "suite.json",
            verify_round=0,
            has_new_migrations=False,
            allow_paths=("docs/tests/**",),
        )
        self.assertIn("DEC-20261229-02", p_verify)
        self.assertIn("严禁因普通设计/实现取舍判 `ESCALATE_USER`", p_verify)


class TestGitGuardsWithLocalBareRemote(unittest.TestCase):
    """在 /tmp/baton-pipeline-test-* 下自建裸仓库作为 origin，逐一测试全部 Git 护栏正反例。"""

    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-git-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.tmp_root.mkdir(parents=True, exist_ok=True)

        self.bare_remote = self.tmp_root / "remote.git"
        self.repo = self.tmp_root / "work"
        subprocess.run(["git", "init", "--bare", "--initial-branch=main", str(self.bare_remote)], check=True, stdout=subprocess.DEVNULL)
        subprocess.run(["git", "clone", str(self.bare_remote), str(self.repo)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self._git(self.repo, ["config", "user.email", "test@example.com"])
        self._git(self.repo, ["config", "user.name", "Test Runner"])

        # 写入 .git/info/exclude 忽略 /.worktrees/
        exclude_file = self.repo / ".git" / "info" / "exclude"
        exclude_file.write_text("/.worktrees/\n", encoding="utf-8")

        # 初始化受保护文件与普通代码文件
        spec_rel = "docs/" + "meta-logic-" + "v" + "9.99.md"
        plan_rel = "docs/" + "implementation-plan-" + "v" + "99.md"
        for rel, content in [
            ("AGENTS.md", "# AGENTS\n"),
            (spec_rel, "# SPEC\n"),
            (plan_rel, "# PLAN\n"),
            ("scripts/auto-pipeline.py", "# entry\n"),
            ("scripts/auto_pipeline/config.py", "# cfg\n"),
            ("docs/process/pipeline-queue.json", "{}\n"),
            ("docs/design/auto-pipeline.md", "# design\n"),
            (".agents/hooks.json", "{}\n"),
            ("server/src/test/resources/lang/TC-NAME.json", "{}\n"),
            ("server/src/test/resources/lang/library-ops-replay.jsonl", "{}\n"),
            ("server/src/test/resources/lang/db-corpus-expected.tsv", "a\tb\n"),
            ("docs/tests/tools/reference_lex.py", "# ref\n"),
            ("server/src/main/resources/db/migration/V5__init.sql", "-- v5\n"),
            ("server/src/main/resources/db/migration/V6__seed.sql", "-- v6\n"),
            ("server/src/main/java/App.java", "class App {}\n"),
        ]:
            p = self.repo / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(content, encoding="utf-8")

        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "init baseline"])
        self._git(self.repo, ["push", "-u", "origin", "main"])
        self.base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        self.spec_rel = spec_rel

    def tearDown(self):
        safe_remove_tmp_baton_dir(self.tmp_root)

    def _git(self, cwd: pathlib.Path, args: list) -> None:
        subprocess.run(["git", "-C", str(cwd)] + args, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _git_out(self, cwd: pathlib.Path, args: list) -> str:
        return subprocess.check_output(["git", "-C", str(cwd)] + args, text=True).strip()

    def test_step_commit_guards_positive_and_all_counterexamples(self):
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", self.base_sha)

        # 反例 1：0 个新提交（且远端无该分支或锚点未前进）
        self._git(step_wt, ["push", "-u", "origin", branch])
        with self.assertRaises(PipelineHaltError) as c_zero:
            verify_step_commit_and_push(self.repo, step_wt, branch, self.base_sha, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_zero.exception.code, "STEP_COMMIT_COUNT_INVALID")

        # 正例：1 个合法提交并推送
        (step_wt / "server/src/main/java/App.java").write_text("class App { int x = 1; }\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: implement step 3.1 execution record"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        sha1 = verify_step_commit_and_push(self.repo, step_wt, branch, self.base_sha, "3.1", self.base_sha, retry_delay_sec=0)

        # 反例 2：工作区有未跟踪文件
        (step_wt / "untracked.tmp").write_text("dirty", encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as c_untracked:
            verify_step_commit_and_push(self.repo, step_wt, branch, self.base_sha, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_untracked.exception.code, "STEP_WORKTREE_NOT_CLEAN")
        (step_wt / "untracked.tmp").unlink()

        # 反例 3：工作区有已跟踪文件未提交修改
        (step_wt / "server/src/main/java/App.java").write_text("class App { int x = 2; }\n", encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as c_mod:
            verify_step_commit_and_push(self.repo, step_wt, branch, self.base_sha, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_mod.exception.code, "STEP_WORKTREE_NOT_CLEAN")
        self._git(step_wt, ["checkout", "--", "server/src/main/java/App.java"])

        # 反例 4：有本地未推送提交
        (step_wt / "server/src/main/java/App.java").write_text("class App { int x = 3; }\n", encoding="utf-8")
        self._git(step_wt, ["commit", "-am", "feat: step 3.1 local unpushed"])
        with self.assertRaises(PipelineHaltError) as c_unpushed:
            verify_step_commit_and_push(self.repo, step_wt, branch, sha1, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_unpushed.exception.code, "STEP_HEAD_MISMATCH_REMOTE")

        # 反例 5：一轮新增 2 个提交并推送
        (step_wt / "server/src/main/java/App.java").write_text("class App { int x = 4; }\n", encoding="utf-8")
        self._git(step_wt, ["commit", "-am", "feat: step 3.1 second commit in same turn"])
        self._git(step_wt, ["push", "origin", branch])
        with self.assertRaises(PipelineHaltError) as c_two:
            verify_step_commit_and_push(self.repo, step_wt, branch, sha1, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_two.exception.code, "STEP_COMMIT_COUNT_INVALID")
        sha_after_two = self._git_out(step_wt, ["rev-parse", "HEAD"])

        # 反例 6：提交说明缺少步骤号
        (step_wt / "server/src/main/java/App.java").write_text("class App { int x = 5; }\n", encoding="utf-8")
        self._git(step_wt, ["commit", "-am", "feat: missing step number in title"])
        self._git(step_wt, ["push", "origin", branch])
        with self.assertRaises(PipelineHaltError) as c_noid:
            verify_step_commit_and_push(self.repo, step_wt, branch, sha_after_two, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_noid.exception.code, "STEP_COMMIT_SUBJECT_MISSING_ID")
        sha_before_amend = self._git_out(step_wt, ["rev-parse", "HEAD"])

        # 反例 7：amend 改写上一轮已推送提交并强推（祖先核对失败）
        (step_wt / "server/src/main/java/App.java").write_text("class App { int x = 6; }\n", encoding="utf-8")
        self._git(step_wt, ["commit", "-a", "--amend", "-m", "feat: step 3.1 amended history"])
        self._git(step_wt, ["push", "--force", "origin", branch])
        with self.assertRaises(PipelineHaltError) as c_amend:
            verify_step_commit_and_push(self.repo, step_wt, branch, sha_before_amend, "3.1", self.base_sha, retry_delay_sec=0)
        self.assertEqual(c_amend.exception.code, "STEP_ANCESTOR_CHECK_FAILED")

        remove_worktree_if_exists(self.repo, step_wt, force=True)

    def test_protected_paths_modify_delete_rename_and_allow_paths(self):
        step_wt, branch = prepare_step_worktree(self.repo, "3.0", self.base_sha)

        # 反例 1：修改规范文件 -> 第 1 类停机
        (step_wt / self.spec_rel).write_text("# tampered\n", encoding="utf-8")
        self._git(step_wt, ["commit", "-am", "bad spec edit 3.0"])
        head1 = self._git_out(step_wt, ["rev-parse", "HEAD"])
        with self.assertRaises(PipelineHaltError) as c_spec:
            check_protected_paths(step_wt, self.base_sha, head1)
        self.assertEqual(c_spec.exception.category, 1)
        self.assertEqual(c_spec.exception.code, "PROTECTED_SPEC_MODIFIED")

        # 反例 2：重命名受保护框架文件 -> 拦截
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        self._git(step_wt, ["mv", "scripts/auto-pipeline.py", "scripts/renamed-pipeline.py"])
        self._git(step_wt, ["commit", "-m", "rename framework 3.0"])
        head2 = self._git_out(step_wt, ["rev-parse", "HEAD"])
        with self.assertRaises(PipelineHaltError) as c_ren:
            check_protected_paths(step_wt, self.base_sha, head2)
        self.assertEqual(c_ren.exception.code, "PROTECTED_PATH_MODIFIED")

        # 反例 3：删除既有用例文件且未在 allow_paths 放行 -> 拦截
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        self._git(step_wt, ["rm", "server/src/test/resources/lang/TC-NAME.json"])
        self._git(step_wt, ["commit", "-m", "delete case 3.0"])
        head3 = self._git_out(step_wt, ["rev-parse", "HEAD"])
        with self.assertRaises(PipelineHaltError) as c_del:
            check_protected_paths(step_wt, self.base_sha, head3, allow_paths=("server/src/test/resources/lang/TC-LINK*.json",))
        self.assertEqual(c_del.exception.code, "PROTECTED_CASE_OR_TOOL_MODIFIED")

        # 正例：3.0 allow_paths 放行 TC-LINK.json 与 docs/tests/tools/reference_link.py
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        (step_wt / "server/src/test/resources/lang/TC-LINK.json").write_text("{}\n", encoding="utf-8")
        (step_wt / "docs/tests/tools/reference_link.py").write_text("# new ref\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "test(3.0): add TC-LINK and reference_link"])
        head4 = self._git_out(step_wt, ["rev-parse", "HEAD"])
        touched = check_protected_paths(
            step_wt,
            self.base_sha,
            head4,
            allow_paths=(
                "docs/tests/**",
                "server/src/test/resources/lang/TC-LINK*.json",
            ),
        )
        self.assertEqual(len(touched), 2)
        remove_worktree_if_exists(self.repo, step_wt, force=True)

    def test_non_ascii_quoted_paths_and_malformed_diff_z_records(self):
        step_wt, _ = prepare_step_worktree(self.repo, "3.2", self.base_sha)

        # 1. 反例：新增带中文后缀的规范副本文件 -> PROTECTED_SPEC_MODIFIED
        cn_spec_rel = "docs/" + "meta-logic-" + "v" + "9.16副本.md"
        (step_wt / cn_spec_rel).write_text("# spec copy\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "add cn spec copy 3.2"])
        h_spec = self._git_out(step_wt, ["rev-parse", "HEAD"])
        with self.assertRaises(PipelineHaltError) as c_spec:
            check_protected_paths(step_wt, self.base_sha, h_spec)
        self.assertEqual(c_spec.exception.category, 1)
        self.assertEqual(c_spec.exception.code, "PROTECTED_SPEC_MODIFIED")

        # 2. 反例：新增 scripts/auto_pipeline/中文.py -> PROTECTED_PATH_MODIFIED
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        (step_wt / "scripts/auto_pipeline/中文.py").write_text("# cn mod\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "add cn pipeline file 3.2"])
        h_fw = self._git_out(step_wt, ["rev-parse", "HEAD"])
        with self.assertRaises(PipelineHaltError) as c_fw:
            check_protected_paths(step_wt, self.base_sha, h_fw)
        self.assertEqual(c_fw.exception.code, "PROTECTED_PATH_MODIFIED")

        # 3. 反例：把受保护用例重命名为中文名 -> 被拦
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        self._git(
            step_wt,
            ["mv", "server/src/test/resources/lang/TC-NAME.json", "server/src/test/resources/lang/中文用例.json"],
        )
        self._git(step_wt, ["commit", "-m", "rename case to cn 3.2"])
        h_ren = self._git_out(step_wt, ["rev-parse", "HEAD"])
        with self.assertRaises(PipelineHaltError) as c_ren:
            check_protected_paths(step_wt, self.base_sha, h_ren)
        self.assertEqual(c_ren.exception.code, "PROTECTED_CASE_OR_TOOL_MODIFIED")

        # 4. 新增迁移文件 server/src/main/resources/db/migration/V7__中文.sql -> has_new_flyway_migrations 返回 True
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        (step_wt / "server/src/main/resources/db/migration/V7__中文.sql").write_text("-- cn mig\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "add cn migration 3.2"])
        h_mig = self._git_out(step_wt, ["rev-parse", "HEAD"])
        self.assertTrue(has_new_flyway_migrations(step_wt, self.base_sha, h_mig))

        # 5. 正例：普通中文文件 docs/design/说明.md -> 不拦，且无新迁移
        self._git(step_wt, ["reset", "--hard", self.base_sha])
        (step_wt / "docs/design/说明.md").write_text("# 说明\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "add normal cn doc 3.2"])
        h_ok = self._git_out(step_wt, ["rev-parse", "HEAD"])
        touched = check_protected_paths(step_wt, self.base_sha, h_ok)
        self.assertEqual(touched, [("A", "docs/design/说明.md")])
        self.assertFalse(has_new_flyway_migrations(step_wt, self.base_sha, h_ok))

        # 6. 反例：不认识的状态码或记录结构不完整 -> 一律第 7 类停机
        with self.assertRaises(PipelineHaltError) as c_unk:
            parse_git_diff_name_status_z("X\x00docs/design/说明.md\x00")
        self.assertEqual(c_unk.exception.category, 7)
        self.assertEqual(c_unk.exception.code, "GIT_DIFF_UNKNOWN_STATUS")

        with self.assertRaises(PipelineHaltError) as c_inc:
            parse_git_diff_name_status_z("R100\x00only_one_path.json\x00")
        self.assertEqual(c_inc.exception.category, 7)
        self.assertEqual(c_inc.exception.code, "GIT_DIFF_Z_INCOMPLETE")

        with self.assertRaises(PipelineHaltError) as c_mal:
            parse_git_diff_name_status_z("A\x00missing_trailing_nul")
        self.assertEqual(c_mal.exception.category, 7)
        self.assertEqual(c_mal.exception.code, "GIT_DIFF_Z_MALFORMED")

        remove_worktree_if_exists(self.repo, step_wt, force=True)

    def test_main_moved_and_readonly_snapshot_ignores_remotes_fetch(self):
        ro_wt = prepare_detached_worktree(self.repo, "review-ro", self.base_sha)
        snap_before = capture_readonly_git_snapshot(self.repo, [ro_wt], retry_delay_sec=0)
        snap_after = capture_readonly_git_snapshot(self.repo, [ro_wt], retry_delay_sec=0)
        verify_readonly_git_unchanged(snap_before, snap_after)

        # 反例 1：本地 main 被悄悄移动
        self._git(self.repo, ["commit", "--allow-empty", "-m", "unauthorized local main commit"])
        with self.assertRaises(PipelineHaltError) as c_loc:
            verify_main_anchored(self.repo, self.base_sha, do_fetch=False)
        self.assertEqual(c_loc.exception.code, "LOCAL_MAIN_MOVED")
        self._git(self.repo, ["reset", "--hard", self.base_sha])

        # 反例 2：远端 origin/main 被另一个克隆推进（R14 分支落后 main 判停）
        other_clone = self.tmp_root / "other_clone"
        subprocess.run(["git", "clone", str(self.bare_remote), str(other_clone)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self._git(other_clone, ["config", "user.email", "other@example.com"])
        self._git(other_clone, ["config", "user.name", "Other"])
        self._git(other_clone, ["commit", "--allow-empty", "-m", "external main advance"])
        self._git(other_clone, ["push", "origin", "main"])
        with self.assertRaises(PipelineHaltError) as c_rem:
            verify_main_anchored(self.repo, self.base_sha, do_fetch=True, retry_delay_sec=0)
        self.assertEqual(c_rem.exception.code, "REMOTE_MAIN_ADVANCED")

        # 同时验证 derive_latest_flyway_version 机械推导最大 V 号为 "6"
        self.assertEqual(derive_latest_flyway_version(self.repo), "6")
        remove_worktree_if_exists(self.repo, ro_wt, force=True)


class TestMysqlAndProcessGuards(unittest.TestCase):
    """使用 baton_check_selftest_<pid> 临时库实测 CHECKSUM TABLE 抓篡改与残留临时库检测，并测 8080/Java 监听护栏。"""

    def setUp(self):
        self.cfg = PipelineConfig(repo_root=SCRIPTS_DIR.parent)
        self.temp_db = f"baton_check_selftest_{os.getpid()}"

    def tearDown(self):
        # 无论成功失败都确保临时库删除干净
        subprocess.run(
            [
                self.cfg.mysql_bin,
                "-h",
                self.cfg.db_host,
                "-P",
                str(self.cfg.db_port),
                "-u",
                self.cfg.db_user,
                "-e",
                f"DROP DATABASE IF EXISTS `{self.temp_db}`;",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    def _mysql_exec(self, sql: str) -> None:
        subprocess.run(
            [
                self.cfg.mysql_bin,
                "-h",
                self.cfg.db_host,
                "-P",
                str(self.cfg.db_port),
                "-u",
                self.cfg.db_user,
                "-e",
                sql,
            ],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )

    def test_checksum_catches_same_rowcount_mutation_and_leftover_temp_db(self):
        self._mysql_exec(
            f"DROP DATABASE IF EXISTS `{self.temp_db}`; "
            f"CREATE DATABASE `{self.temp_db}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; "
            f"CREATE TABLE `{self.temp_db}`.items (id INT PRIMARY KEY, val VARCHAR(64) NOT NULL); "
            f"INSERT INTO `{self.temp_db}`.items VALUES (1, 'alpha'), (2, 'beta');"
        )

        # 反例 1：存在 baton_check_ 临时库时 verify_no_temp_check_databases 必须拦截
        with self.assertRaises(PipelineHaltError) as c_leftover:
            verify_no_temp_check_databases(self.cfg)
        self.assertEqual(c_leftover.exception.code, "LEFTOVER_TEMP_DB")

        # 采集快照 1，确认未改动时通过
        snap1 = capture_db_snapshot(self.cfg, db_name=self.temp_db)
        snap2 = capture_db_snapshot(self.cfg, db_name=self.temp_db)
        verify_db_snapshot_unchanged(snap1, snap2)

        # 反例 2：表行数仍为 2 行，但单行内容由 'beta' 被改为 'gamma' -> CHECKSUM TABLE 必须抓到！
        self._mysql_exec(f"UPDATE `{self.temp_db}`.items SET val = 'gamma' WHERE id = 2;")
        snap3 = capture_db_snapshot(self.cfg, db_name=self.temp_db)
        self.assertEqual(snap1["tables"]["items"]["count"], 2)
        self.assertEqual(snap3["tables"]["items"]["count"], 2)
        with self.assertRaises(PipelineHaltError) as c_chk:
            verify_db_snapshot_unchanged(snap1, snap3)
        self.assertEqual(c_chk.exception.code, "DB_SNAPSHOT_CHANGED")

        # 删库并确认无残留
        self._mysql_exec(f"DROP DATABASE `{self.temp_db}`;")
        self.assertNotIn(self.temp_db, list_temp_check_databases(self.cfg))

    def test_post_restart_db_delta_verification(self):
        base_snap = {
            "database": "baton",
            "tables": {
                "flyway_schema_history": {"count": 5, "checksum": "111"},
                "type_def": {"count": 14, "checksum": "222"},
            },
            "flyway_last": {"version": "6", "success": "1"},
        }
        # 新迁移步增加了一张表 link_exec，行数 0
        after_snap = {
            "database": "baton",
            "tables": {
                "flyway_schema_history": {"count": 6, "checksum": "999"},
                "type_def": {"count": 14, "checksum": "222"},
                "link_exec": {"count": 0, "checksum": "0"},
            },
            "flyway_last": {"version": "7", "success": "1"},
        }
        verify_post_restart_db_snapshot(
            base_snap,
            after_snap,
            derived_flyway_version="7",
            has_new_migrations=True,
            declared_db_delta={"table_counts": {"link_exec": 0}},
        )
        # 反例：缺少 declared_db_delta 时判停
        with self.assertRaises(PipelineHaltError) as ctx:
            verify_post_restart_db_snapshot(
                base_snap,
                after_snap,
                derived_flyway_version="7",
                has_new_migrations=True,
                declared_db_delta=None,
            )
        self.assertEqual(ctx.exception.code, "MISSING_DECLARED_DB_DELTA")

    def test_8080_pid_change_extra_java_listener_and_live_lsof(self):
        fixture_normal = (
            "COMMAND   PID USER   FD   TYPE             DEVICE SIZE/OFF NODE NAME\n"
            "java    15755 miao   24u  IPv6 0xd8be085829407f8f      0t0  TCP 127.0.0.1:8080 (LISTEN)\n"
            "mysqld    900 miao   30u  IPv4 0x1111111111111111      0t0  TCP 127.0.0.1:3306 (LISTEN)\n"
        )
        parsed = parse_lsof_java_listeners(fixture_normal)
        self.assertEqual(parsed, {15755: [8080]})
        self.assertEqual(verify_java_listeners_guard(parsed, port_8080=8080, expected_pid=15755), 15755)

        # 反例 1：8080 进程号在调用期间变化
        with self.assertRaises(PipelineHaltError) as c_pid:
            verify_java_listeners_guard(parsed, port_8080=8080, expected_pid=99999)
        self.assertEqual(c_pid.exception.code, "PORT_8080_PID_CHANGED")

        # 反例 2：多出一个遗留 Java 监听进程（如模型自启的 18089 未关）
        fixture_extra = (
            fixture_normal
            + "java    44321 miao   25u  IPv6 0x2222222222222222      0t0  TCP 127.0.0.1:18089 (LISTEN)\n"
        )
        parsed_extra = parse_lsof_java_listeners(fixture_extra)
        with self.assertRaises(PipelineHaltError) as c_extra:
            verify_java_listeners_guard(parsed_extra, port_8080=8080, expected_pid=15755)
        self.assertEqual(c_extra.exception.code, "EXTRA_JAVA_LISTENER_DETECTED")

        # 真实 lsof 读取核验（本机 8080 正在运行）
        live_listeners = inspect_live_java_listeners()
        live_pid = verify_java_listeners_guard(live_listeners, port_8080=8080)
        self.assertGreater(live_pid, 0)

    def test_surefire_and_casecheck_output_parsers(self):
        log_ok = (
            "[INFO] Results:\n[INFO]\n[INFO] Tests run: 1634, Failures: 0, Errors: 0, Skipped: 0\n"
            "[INFO] Results:\n[INFO]\n[INFO] Tests run: 9, Failures: 0, Errors: 0, Skipped: 0\n"
        )
        blks = parse_surefire_summaries(log_ok, expected_min_blocks=2)
        self.assertEqual(len(blks), 2)
        self.assertEqual(blks[0]["tests_run"], 1634)

        # 反例：存在失败用例时抛异常
        with self.assertRaises(ValueError):
            parse_surefire_summaries("[INFO] Tests run: 10, Failures: 1, Errors: 0, Skipped: 0\n")

        cc_ok = "用例组 15 个，用例 1410 个，矩阵格子 1395 个\n参考实现：1410 个与期望一致，0 个不一致\n全部通过\n"
        self.assertEqual(parse_casecheck_total_cases(cc_ok), 1410)
        with self.assertRaises(ValueError):
            parse_casecheck_total_cases("用例组 15 个，用例 1410 个\n存在失败\n")


class TestDeriveRegisteredWorkbenchCases(unittest.TestCase):
    """DEC-20261217-01：覆盖 Java DefaultCapabilities 已注册用例组推导、x.0 未注册用例过渡期共存及白名单反例。"""

    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-reg-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.tmp_root.mkdir(parents=True, exist_ok=True)
        self.lang_dir = self.tmp_root / "server" / "src" / "test" / "resources" / "lang"
        self.lang_dir.mkdir(parents=True, exist_ok=True)

    def tearDown(self):
        safe_remove_tmp_baton_dir(self.tmp_root)

    def test_maven_version_sort_key_numeric_order(self):
        versions = ["2.17.2", "2.9.9", "2.18.0-rc1", "2.18.0", "2.10.1"]
        ordered = sorted(versions, key=_maven_version_sort_key)
        self.assertEqual(ordered, ["2.9.9", "2.10.1", "2.17.2", "2.18.0-rc1", "2.18.0"])

    def test_real_worktree_derives_exact_registered_cases_via_java_probe(self):
        real_root = SCRIPTS_DIR.parent
        total, groups = derive_registered_workbench_cases(real_root)
        self.assertGreaterEqual(total, 1410)
        self.assertGreaterEqual(len(groups), 15)
        self.assertEqual(groups[0], "TC-NAME")
        self.assertIn("TC-V-IO", groups)
        lang_dir = real_root / "server" / "src" / "test" / "resources" / "lang"
        independent_sum = sum(
            len(json.loads((lang_dir / f"{g}.json").read_text(encoding="utf-8"))["cases"])
            for g in groups
        )
        self.assertEqual(total, independent_sum)

    def test_x0_unregistered_case_files_do_not_shift_registered_total_and_counterexamples(self):
        # 构造模拟仓库：TC-REG-A (2 例)、TC-REG-B (1 例) 已注册；x.0 新增 TC-LINK (5 例)、TC-PLAN (4 例) 尚未在 Java 注册
        (self.lang_dir / "TC-REG-A.json").write_text(
            json.dumps({
                "group": "TC-REG-A",
                "cases": [{"id": "TC-REG-A-01"}, {"id": "TC-REG-A-02"}],
            }),
            encoding="utf-8",
        )
        (self.lang_dir / "TC-REG-B.json").write_text(
            json.dumps({
                "group": "TC-REG-B",
                "cases": [{"id": "TC-REG-B-01"}],
            }),
            encoding="utf-8",
        )
        (self.lang_dir / "TC-LINK.json").write_text(
            json.dumps({
                "group": "TC-LINK",
                "cases": [{"id": f"TC-LINK-0{i}"} for i in range(1, 6)],
            }),
            encoding="utf-8",
        )
        (self.lang_dir / "TC-PLAN.json").write_text(
            json.dumps({
                "group": "TC-PLAN",
                "cases": [{"id": f"TC-PLAN-0{i}"} for i in range(1, 5)],
            }),
            encoding="utf-8",
        )

        # 正例：x.0 过渡期仅统计已注册组 2 + 1 = 3 例，未注册的 TC-LINK / TC-PLAN 不计入验证台已注册总数
        reg_total, reg_groups = derive_registered_workbench_cases(
            self.tmp_root,
            registered_groups_override=["TC-REG-A", "TC-REG-B"],
        )
        self.assertEqual(reg_total, 3)
        self.assertEqual(reg_groups, ["TC-REG-A", "TC-REG-B"])

        # 反例 1：已注册组列表为空 -> DERIVED_REGISTERED_GROUPS_EMPTY
        with self.assertRaises(PipelineHaltError) as c_empty:
            derive_registered_workbench_cases(self.tmp_root, registered_groups_override=[])
        self.assertEqual(c_empty.exception.code, "DERIVED_REGISTERED_GROUPS_EMPTY")

        # 反例 2：非法组名或空字符串 -> REGISTERED_GROUP_NAME_INVALID
        for bad_override in (["BAD-NAME"], ["TC-REG-A", ""]):
            with self.assertRaises(PipelineHaltError) as c_name:
                derive_registered_workbench_cases(self.tmp_root, registered_groups_override=bad_override)
            self.assertEqual(c_name.exception.code, "REGISTERED_GROUP_NAME_INVALID")

        # 反例 3：重复组名 -> REGISTERED_GROUP_DUPLICATE
        with self.assertRaises(PipelineHaltError) as c_dup_grp:
            derive_registered_workbench_cases(
                self.tmp_root,
                registered_groups_override=["TC-REG-A", "TC-REG-A"],
            )
        self.assertEqual(c_dup_grp.exception.code, "REGISTERED_GROUP_DUPLICATE")

        # 反例 4：已注册组文件缺失 -> REGISTERED_CASE_FILE_MISSING
        with self.assertRaises(PipelineHaltError) as c_miss:
            derive_registered_workbench_cases(
                self.tmp_root,
                registered_groups_override=["TC-REG-A", "TC-NO-SUCH"],
            )
        self.assertEqual(c_miss.exception.code, "REGISTERED_CASE_FILE_MISSING")

        # 反例 5：文件内 group 字段不匹配 -> REGISTERED_CASE_GROUP_MISMATCH
        (self.lang_dir / "TC-MISMATCH.json").write_text(
            json.dumps({"group": "TC-OTHER", "cases": [{"id": "TC-OTHER-01"}]}),
            encoding="utf-8",
        )
        with self.assertRaises(PipelineHaltError) as c_gm:
            derive_registered_workbench_cases(self.tmp_root, registered_groups_override=["TC-MISMATCH"])
        self.assertEqual(c_gm.exception.code, "REGISTERED_CASE_GROUP_MISMATCH")

        # 反例 6：跨已注册组出现重复用例 ID -> REGISTERED_CASE_ID_DUPLICATE
        (self.lang_dir / "TC-DUP-ID.json").write_text(
            json.dumps({"group": "TC-DUP-ID", "cases": [{"id": "TC-REG-A-01"}]}),
            encoding="utf-8",
        )
        with self.assertRaises(PipelineHaltError) as c_dupid:
            derive_registered_workbench_cases(
                self.tmp_root,
                registered_groups_override=["TC-REG-A", "TC-DUP-ID"],
            )
        self.assertEqual(c_dupid.exception.code, "REGISTERED_CASE_ID_DUPLICATE")

        # 反例 7：已注册组总用例数为 0 -> DERIVED_REGISTERED_CASES_ZERO
        (self.lang_dir / "TC-ZERO.json").write_text(
            json.dumps({"group": "TC-ZERO", "cases": []}),
            encoding="utf-8",
        )
        with self.assertRaises(PipelineHaltError) as c_zero:
            derive_registered_workbench_cases(self.tmp_root, registered_groups_override=["TC-ZERO"])
        self.assertEqual(c_zero.exception.code, "DERIVED_REGISTERED_CASES_ZERO")


if __name__ == "__main__":
    unittest.main()
