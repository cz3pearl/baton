#!/usr/bin/env python3
"""提交 5 单元与反例测试：覆盖状态机全流程、VERIFY_SUITE 失败转 FIX_LOOP、合入器、断点续跑锚点校验及真实配置模板。"""

from __future__ import annotations

import contextlib
import http.server
import importlib.util
import io
import json
import os
import pathlib
import subprocess
import sys
import threading
import unittest

SCRIPTS_DIR = pathlib.Path(__file__).resolve().parents[2]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from typing import Optional
from unittest import mock

from auto_pipeline.config import (
    EXIT_CODE_GATE,
    EXIT_CODE_HALT,
    EXIT_CODE_OK,
    MAX_PLAN_FIX_ROUNDS,
    PipelineConfig,
    PipelineHaltError,
    discover_spec_and_plan,
    extract_plan_step_row,
    load_pipeline_queue,
)
from auto_pipeline.merger import (
    SuiteCommands,
    check_delivery_note,
    run_merge_stage_1,
    run_merge_stage_3,
    verify_merge_stage1_cleanup,
)
from auto_pipeline.notifier import (
    append_completed_step_ledger,
    load_completed_steps_ledger,
    load_validated_state,
    save_validated_state,
)
from auto_pipeline.worktrees import (
    prepare_detached_worktree,
    prepare_step_worktree,
    remove_worktree_if_exists,
    safe_remove_tmp_baton_dir,
)

# 动态加载 scripts/auto-pipeline.py 模块
_CLI_PATH = SCRIPTS_DIR / "auto-pipeline.py"
_SPEC = importlib.util.spec_from_file_location("auto_pipeline_cli", _CLI_PATH)
assert _SPEC and _SPEC.loader
auto_pipeline_cli = importlib.util.module_from_spec(_SPEC)
sys.modules["auto_pipeline_cli"] = auto_pipeline_cli
_SPEC.loader.exec_module(auto_pipeline_cli)

PipelineDeps = auto_pipeline_cli.PipelineDeps
PipelineEngine = auto_pipeline_cli.PipelineEngine

FAKE_AGY_PATH = pathlib.Path(__file__).resolve().parent / "fake_agy.py"
REAL_WORKTREE_ROOT = SCRIPTS_DIR.parent


class TestRealRepoSchemasSettingsAndQueue(unittest.TestCase):
    """核对仓库内真实的队列、4 份 JSON Schema 与会话权限模板。"""

    def test_real_queue_schemas_and_settings(self):
        cfg = PipelineConfig(repo_root=REAL_WORKTREE_ROOT)
        items = load_pipeline_queue(cfg.queue_path)
        self.assertEqual(
            [it.item_id for it in items],
            [
                "gate-stage-2-retro",
                "2.11",
                "3.0",
                "3.1",
                "3.2",
                "3.3",
                "3.4",
                "milestone-3",
                "P.1a",
                "P.1b",
                "P.2",
                "P.3",
                "4.0",
                "4.1",
                "4.2",
                "4.3",
                "4.4",
                "4.5",
                "4.6",
                "milestone-4",
                "5.0",
                "5.1",
                "5.2",
                "5.3",
                "5.4",
                "5.5",
                "5.6",
                "5.7",
                "5.8",
                "5.9",
                "milestone-5",
                "6.0",
                "6.1",
                "6.2",
                "6.3",
                "6.4",
                "milestone-6",
                "7.0",
                "7.1",
                "7.2",
                "7.3",
                "7.4",
                "7.5",
                "milestone-7",
                "8.0",
                "8.1",
                "8.2",
                "8.3",
                "8.4",
                "milestone-8",
                "9.1",
                "gate-step-9-2-agents",
                "9.2",
                "milestone-9",
            ],
        )
        q_by_id = {it.item_id: it for it in items}
        self.assertIn(items[0].status, ("OPEN", "RESOLVED"))
        self.assertEqual(q_by_id["milestone-3"].status, "RESOLVED")
        self.assertEqual(q_by_id["milestone-4"].status, "RESOLVED")
        self.assertEqual(q_by_id["milestone-5"].status, "RESOLVED")
        self.assertEqual(q_by_id["milestone-6"].status, "RESOLVED")
        self.assertEqual(q_by_id["milestone-7"].status, "OPEN")
        self.assertEqual(q_by_id["milestone-8"].status, "OPEN")
        self.assertEqual(q_by_id["gate-step-9-2-agents"].status, "OPEN")
        self.assertEqual(q_by_id["milestone-9"].status, "OPEN")
        self.assertEqual(
            q_by_id["5.0"].allow_paths,
            (
                "docs/tests/**",
                "server/src/test/resources/lang/TC-RUN*.json",
                "server/src/test/resources/lang/TC-RENDER*.json",
            ),
        )
        self.assertEqual(
            q_by_id["6.0"].allow_paths,
            (
                "docs/tests/**",
                "server/src/test/resources/lang/TC-RUN*.json",
            ),
        )
        self.assertEqual(
            q_by_id["7.0"].allow_paths,
            (
                "docs/tests/**",
                "server/src/test/resources/lang/TC-RUN*.json",
                "server/src/test/resources/lang/TC-DYN*.json",
                "server/src/test/resources/lang/TC-RENDER*.json",
            ),
        )
        self.assertEqual(
            q_by_id["8.0"].allow_paths,
            (
                "docs/tests/**",
                "server/src/test/resources/lang/TC-RUN*.json",
                "server/src/test/resources/lang/TC-CHAIN*.json",
                "server/src/test/resources/lang/TC-LINK*.json",
            ),
        )
        self.assertEqual(items[-1].status, "OPEN")

        _, plan_rel = discover_spec_and_plan(REAL_WORKTREE_ROOT)
        plan_path = REAL_WORKTREE_ROOT / plan_rel
        for it in items:
            if it.kind == "PLAN_STEP":
                info = extract_plan_step_row(plan_path, it.item_id)
                self.assertEqual(info.step_id, it.item_id)

        settings = json.loads(cfg.settings_template_path.read_text(encoding="utf-8"))
        self.assertNotIn("$schema", settings)
        self.assertEqual(settings["toolPermission"], "always-proceed")
        self.assertFalse(settings["enableTerminalSandbox"])
        deny = set(settings["permissions"]["deny"])
        for rule in ("command(rm -r -f)", "command(rm -Rf)", "command(rm -fr)", "command(rm --recursive)"):
            self.assertIn(rule, deny)

        for name in (
            "gen_plan_prompt.schema.json",
            "review_plan.schema.json",
            "gen_impl_prompt.schema.json",
            "verify_impl.schema.json",
        ):
            sc = json.loads((cfg.schemas_dir / name).read_text(encoding="utf-8"))
            self.assertIs(sc.get("additionalProperties"), False, f"{name} 必须设置 additionalProperties=false")


class TestDeliveryNoteCheck(unittest.TestCase):
    """VERIFY_SUITE 第 4 项：本步交付说明 docs/delivery/<步骤>.json 的白名单机械核对。"""

    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-dn-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.wt = self.tmp_root / "wt"
        (self.wt / "docs" / "delivery").mkdir(parents=True)
        self.outside = self.tmp_root / "outside"
        self.outside.mkdir(parents=True)

    def tearDown(self):
        safe_remove_tmp_baton_dir(self.tmp_root)

    def _note(self, step_id: str) -> pathlib.Path:
        return self.wt / "docs" / "delivery" / f"{step_id}.json"

    def _write_obj(self, step_id: str, obj) -> None:
        self._note(step_id).write_text(json.dumps(obj, ensure_ascii=False) + "\n", encoding="utf-8")

    def test_valid_notes_pass_including_extra_fields_and_letter_step_ids(self):
        self._write_obj("3.1", {"format": "baton-delivery/1", "step": "3.1"})
        self.assertIsNone(check_delivery_note(self.wt, "3.1"))
        self._write_obj("P.1", {"format": "baton-delivery/1", "step": "P.1", "summary": "交付说明", "features": []})
        self.assertIsNone(check_delivery_note(self.wt, "P.1"))
        self._write_obj("2.9a", {"format": "baton-delivery/1", "step": "2.9a"})
        self.assertIsNone(check_delivery_note(self.wt, "2.9a"))

    def test_missing_note_or_directory_in_place_of_file_fails(self):
        msg = check_delivery_note(self.wt, "4.1")
        self.assertIsNotNone(msg)
        self.assertIn("缺少本步交付说明", msg)
        self.assertIn("docs/delivery/4.1.json", msg)
        self._note("4.2").mkdir()
        msg2 = check_delivery_note(self.wt, "4.2")
        self.assertIsNotNone(msg2)
        self.assertIn("缺少本步交付说明", msg2)

    def test_symlinked_note_or_symlinked_parent_directory_fails(self):
        target = self.outside / "3.1.json"
        target.write_text(json.dumps({"format": "baton-delivery/1", "step": "3.1"}) + "\n", encoding="utf-8")
        self._note("3.1").symlink_to(target)
        msg = check_delivery_note(self.wt, "3.1")
        self.assertIsNotNone(msg)
        self.assertIn("符号链接", msg)

        wt2 = self.tmp_root / "wt2"
        (wt2 / "docs").mkdir(parents=True)
        (wt2 / "docs" / "delivery").symlink_to(self.outside, target_is_directory=True)
        msg2 = check_delivery_note(wt2, "3.1")
        self.assertIsNotNone(msg2)
        self.assertIn("工作树之外", msg2)

    def test_non_utf8_invalid_json_duplicate_keys_and_non_object_fail(self):
        self._note("3.1").write_bytes(b"\xff\xfe{}")
        self.assertIn("不是 UTF-8", check_delivery_note(self.wt, "3.1") or "")
        self._note("3.1").write_text("{not json", encoding="utf-8")
        self.assertIn("不是合法 JSON", check_delivery_note(self.wt, "3.1") or "")
        self._note("3.1").write_text(
            '{"format": "baton-delivery/1", "step": "3.1", "step": "3.1"}\n', encoding="utf-8"
        )
        self.assertIn("重复键", check_delivery_note(self.wt, "3.1") or "")
        self._write_obj("3.1", [{"format": "baton-delivery/1", "step": "3.1"}])
        self.assertIn("顶层必须是 JSON 对象", check_delivery_note(self.wt, "3.1") or "")

    def test_wrong_format_or_step_and_oversized_note_fail(self):
        for bad_fmt in (None, "baton-delivery/2", "BATON-DELIVERY/1", " baton-delivery/1"):
            obj = {"step": "3.1"}
            if bad_fmt is not None:
                obj["format"] = bad_fmt
            self._write_obj("3.1", obj)
            self.assertIn("format 必须为", check_delivery_note(self.wt, "3.1") or "", bad_fmt)
        for bad_step in (None, "3.10", "3.1 ", 3.1, "P.1"):
            obj = {"format": "baton-delivery/1"}
            if bad_step is not None:
                obj["step"] = bad_step
            self._write_obj("3.1", obj)
            self.assertIn("step 必须为", check_delivery_note(self.wt, "3.1") or "", bad_step)
        big = {"format": "baton-delivery/1", "step": "3.1", "summary": "x" * 300000}
        self._write_obj("3.1", big)
        self.assertIn("超过上限", check_delivery_note(self.wt, "3.1") or "")


class TestStateMachineMergerAndResume(unittest.TestCase):
    """使用 /tmp/baton-pipeline-test-* 自建裸仓库与 fake_agy.py 端到端测试状态机与反例。"""

    def setUp(self):
        self.tmp_root = pathlib.Path(f"/tmp/baton-pipeline-test-sm-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_root)
        self.tmp_root.mkdir(parents=True, exist_ok=True)
        os.chmod(FAKE_AGY_PATH, 0o755)

        self.bare_remote = self.tmp_root / "remote.git"
        self.repo = self.tmp_root / "work"
        subprocess.run(["git", "init", "--bare", "--initial-branch=main", str(self.bare_remote)], check=True, stdout=subprocess.DEVNULL)
        subprocess.run(["git", "clone", str(self.bare_remote), str(self.repo)], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self._git(self.repo, ["config", "user.email", "test@example.com"])
        self._git(self.repo, ["config", "user.name", "Test Runner"])
        (self.repo / ".git" / "info" / "exclude").write_text("/.worktrees/\n", encoding="utf-8")

        # 复制真实 schemas 与 settings 到测试仓库
        src_ap = REAL_WORKTREE_ROOT / "scripts" / "auto_pipeline"
        dst_schemas = self.repo / "scripts" / "auto_pipeline" / "schemas"
        dst_settings = self.repo / "scripts" / "auto_pipeline" / "settings"
        dst_schemas.mkdir(parents=True)
        dst_settings.mkdir(parents=True)
        for sf in (src_ap / "schemas").glob("*.json"):
            (dst_schemas / sf.name).write_text(sf.read_text(encoding="utf-8"), encoding="utf-8")
        (dst_settings / "agy-autonomous-settings.json").write_text(
            (src_ap / "settings" / "agy-autonomous-settings.json").read_text(encoding="utf-8"),
            encoding="utf-8",
        )

        spec_rel = "docs/" + "meta-logic-" + "v" + "9.99.md"
        plan_rel = "docs/" + "implementation-plan-" + "v" + "99.md"
        (self.repo / "docs" / "process").mkdir(parents=True)
        (self.repo / "docs" / "milestones").mkdir(parents=True)
        (self.repo / "docs" / "tests").mkdir(parents=True)
        (self.repo / "server" / "src" / "main" / "resources" / "db" / "migration").mkdir(parents=True)

        (self.repo / "AGENTS.md").write_text("# AGENTS\n", encoding="utf-8")
        (self.repo / spec_rel).write_text("# SPEC\n", encoding="utf-8")
        (self.repo / plan_rel).write_text(
            "| 步骤 | 做什么 | 验收 | 规范 |\n"
            "|---|---|---|---|\n"
            "| 3.0 | 本阶段测试用例设计与评审 | 覆盖矩阵没有空格 | 五、1–3 |\n"
            "| 3.1 | 执行记录：单环节的执行 | TC-LINK 中执行记录的用例通过 | 五、2 |\n",
            encoding="utf-8",
        )
        (self.repo / "docs/milestones/stage-2.md").write_text("## 4. C 部分\n", encoding="utf-8")
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n", encoding="utf-8")
        (self.repo / "docs/process/review-checklist.md").write_text("# checklist\n", encoding="utf-8")
        (self.repo / "docs/tests/README.md").write_text("# tests\n", encoding="utf-8")
        (self.repo / "server/src/main/resources/db/migration/V6__seed.sql").write_text("-- v6\n", encoding="utf-8")
        # 交付说明：为各测试中会走到 VERIFY_SUITE 的步骤（3.0、3.1、4.0）预置最小交付说明；
        # 交付说明核对的专项测试会先删掉对应文件，再验证缺失时进入修正轮。
        (self.repo / "docs" / "delivery").mkdir(parents=True)
        for sid in ("3.0", "3.1", "4.0"):
            (self.repo / "docs" / "delivery" / f"{sid}.json").write_text(
                json.dumps({"format": "baton-delivery/1", "step": sid}, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
        self._write_queue(gate_status="OPEN")

        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "init test repo"])
        self._git(self.repo, ["push", "-u", "origin", "main"])

        self.fake_state_path = self.tmp_root / "fake_agy_state.json"
        os.environ["FAKE_AGY_STATE_FILE"] = str(self.fake_state_path)

        self.runs_root = self.tmp_root / "runs"
        self.cfg = PipelineConfig(
            repo_root=self.repo,
            runs_root=self.runs_root,
            agy_bin=str(FAKE_AGY_PATH),
            retry_model_delay_sec=0.01,
            retry_model_network_delays_sec=(0.01, 0.01, 0.01),
            retry_git_delay_sec=0.01,
            enable_osascript=False,
        )

        self.ticket_calls = []
        self.backup_calls = []
        self.merge2_calls = []
        self.merge3_calls = []
        self.suite_counter = {"n": 0}
        self.fail_first_suite = False

        self.fake_db_snap = {
            "database": "baton",
            "tables": {"type_def": {"count": 14, "checksum": "12345"}},
            "flyway_last": {"version": "6", "success": "1"},
        }

    def tearDown(self):
        os.environ.pop("FAKE_AGY_STATE_FILE", None)
        safe_remove_tmp_baton_dir(self.tmp_root)

    def _git(self, cwd: pathlib.Path, args: list) -> None:
        subprocess.run(["git", "-C", str(cwd)] + args, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _git_out(self, cwd: pathlib.Path, args: list) -> str:
        return subprocess.check_output(["git", "-C", str(cwd)] + args, text=True).strip()

    def _write_queue(self, gate_status: str = "OPEN") -> None:
        q = {
            "schema_version": 1,
            "items": [
                {"id": "gate-stage-2-retro", "kind": "USER_DECISION_GATE", "title": "前置门禁", "status": gate_status},
                {"id": "3.0", "kind": "PLAN_STEP", "title": "用例设计", "allow_paths": ["docs/tests/**"]},
                {"id": "3.1", "kind": "PLAN_STEP", "title": "执行记录"},
                {"id": "milestone-3", "kind": "MILESTONE_GATE", "title": "阶段 3 里程碑", "status": "OPEN"},
            ],
        }
        (self.repo / "docs/process/pipeline-queue.json").write_text(json.dumps(q, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    def _make_deps(self) -> PipelineDeps:
        def _check_cmd_script():
            # 通过一个外部小脚本模拟第一次 VERIFY_SUITE 失败、第二次成功
            helper = self.tmp_root / "fake_suite_check.py"
            cnt_file = self.tmp_root / "suite_cnt.txt"
            helper.write_text(
                "import pathlib, sys\n"
                f"p = pathlib.Path({str(cnt_file)!r})\n"
                "n = int(p.read_text()) if p.exists() else 0\n"
                "p.write_text(str(n + 1))\n"
                f"if {self.fail_first_suite!r} and n == 0:\n"
                "    print('[INFO] Results:\\n[INFO] Tests run: 10, Failures: 1, Errors: 0, Skipped: 0')\n"
                "    sys.exit(1)\n"
                "print('[INFO] Results:\\n[INFO] Tests run: 1634, Failures: 0, Errors: 0, Skipped: 0')\n"
                "print('[INFO] Results:\\n[INFO] Tests run: 9, Failures: 0, Errors: 0, Skipped: 0')\n",
                encoding="utf-8",
            )
            return [sys.executable, str(helper)]

        suite_cmds = SuiteCommands(
            check_sh_cmd=_check_cmd_script(),
            mysql_mvn_cmd_builder=lambda db, wt: [
                sys.executable,
                "-c",
                "print('[INFO] Results:\\n[INFO] Tests run: 15, Failures: 0, Errors: 0, Skipped: 0')",
            ],
            casecheck_cmd=[
                sys.executable,
                "-c",
                "print('用例组 15 个，用例 1410 个，矩阵格子 1395 个\\n全部通过')",
            ],
        )

        def _backup(cfg, path: pathlib.Path):
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("-- mysqldump readonly backup\n", encoding="utf-8")
            self.backup_calls.append(str(path))

        def _create_ticket(cfg, run_id, step_info):
            code = f"REQ-TEST-{len(self.ticket_calls) + 1:03d}"
            self.ticket_calls.append((run_id, step_info.step_id, code))
            return code

        def _merge2(cfg, pre_pid, step_dir: pathlib.Path):
            (step_dir / "08-merge-stage2.log").write_text("restarted ok\n", encoding="utf-8")
            self.merge2_calls.append(pre_pid)
            return 22222

        def _merge3(cfg, **kwargs):
            (kwargs["step_dir"] / "08-merge-stage3.json").write_text('{"ok": true}\n', encoding="utf-8")
            self.merge3_calls.append(kwargs["step_id"])
            return {"ok": True}

        return PipelineDeps(
            ensure_8080_fn=lambda cfg: 11111,
            verify_post_8080_fn=lambda cfg, pid: None,
            verify_no_temp_db_fn=lambda cfg, lbl="": None,
            capture_db_fn=lambda cfg: json.loads(json.dumps(self.fake_db_snap)),
            backup_db_fn=_backup,
            create_ticket_fn=_create_ticket,
            merge_stage_2_fn=_merge2,
            merge_stage_3_fn=_merge3,
            suite_cmds=suite_cmds,
            suite_skip_live_env_guards=True,
        )

    def _write_fake_calls(self, calls: list) -> None:
        self.fake_state_path.write_text(json.dumps({"cursor": 0, "calls": calls}, ensure_ascii=False), encoding="utf-8")

    def test_missing_delivery_note_fails_suite_then_fix_loop_adds_it_and_merges(self):
        # 去掉预置的 3.1 交付说明，并直接跑 3.1 -> milestone-3(OPEN)
        q = {
            "schema_version": 1,
            "items": [
                {"id": "gate-stage-2-retro", "kind": "USER_DECISION_GATE", "title": "门禁", "status": "RESOLVED"},
                {"id": "3.1", "kind": "PLAN_STEP", "title": "执行记录"},
                {"id": "milestone-3", "kind": "MILESTONE_GATE", "title": "阶段 3 里程碑", "status": "OPEN"},
            ],
        }
        (self.repo / "docs/process/pipeline-queue.json").write_text(json.dumps(q, ensure_ascii=False) + "\n", encoding="utf-8")
        self._git(self.repo, ["rm", "-q", "docs/delivery/3.1.json"])
        self._git(self.repo, ["commit", "-am", "drop seeded 3.1 delivery note for test"])
        self._git(self.repo, ["push", "origin", "main"])
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        note_31 = json.dumps({"format": "baton-delivery/1", "step": "3.1", "summary": "执行记录"}, ensure_ascii=False) + "\n"
        self.fail_first_suite = False
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "g1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "请输出 3.1 方案。",
                        "escalation_reason": "",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {"conversation_id": "d1", "status": "SUCCESS", "response": "# 3.1 方案\n\n## 与提示不一致之处\n无\n"},
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "rv1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 方案通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gi1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [{"id": "sg1", "title": "实现执行记录", "prompt_markdown": "在分支实现 3.1 并推送。"}],
                    },
                },
            },
            # IMPLEMENT s1：只提交实现，漏写交付说明
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/ExecRecord.java": "class ExecRecord {}\n"},
                    "commits": ["feat(link): 实现单环节执行记录 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {"conversation_id": "im1", "status": "SUCCESS", "response": "已提交。\n\n## 与方案不一致之处\n无\n"},
            },
            # VERIFY_SUITE r0 因缺交付说明失败 -> FIX_LOOP r1：补交付说明
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"docs/delivery/3.1.json": note_31},
                    "commits": ["docs(delivery): 补写交付说明 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {"conversation_id": "fx1", "status": "SUCCESS", "response": "已补交付说明。\n\n## 与方案不一致之处\n无\n"},
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "vi1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])

        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.start_new(mode="run")
        self.assertEqual(rc, EXIT_CODE_GATE)
        self.assertEqual(self.merge3_calls, ["3.1"])

        run_dir = (self.runs_root / "latest").resolve()
        step_dir = run_dir / "steps" / "3.1"
        r0 = json.loads((step_dir / "05b-suite-r0.json").read_text(encoding="utf-8"))
        self.assertFalse(r0["passed"])
        self.assertEqual(r0["delivery_note"], "docs/delivery/3.1.json")
        self.assertEqual(len(r0["failures"]), 1)
        self.assertIn("4. 交付说明核对未通过", r0["failures"][0])
        self.assertIn("缺少本步交付说明 `docs/delivery/3.1.json`", r0["failures"][0])
        fix_sgs = json.loads((step_dir / "07-fix-r1-subgoals.json").read_text(encoding="utf-8"))["subgoals"]
        self.assertIn("交付说明核对未通过", fix_sgs[0]["prompt_markdown"])
        r1 = json.loads((step_dir / "05b-suite-r1.json").read_text(encoding="utf-8"))
        self.assertTrue(r1["passed"])
        self.assertEqual(r1["failures"], [])

        gi_in = sorted(step_dir.glob("04-gen-impl-prompt*.in.md"))
        self.assertTrue(gi_in)
        self.assertIn("最后一个子目标必须写入本步交付说明 `docs/delivery/3.1.json`", gi_in[0].read_text(encoding="utf-8"))
        vi_in = sorted(step_dir.glob("06-verify-r*.in.md"))
        self.assertTrue(vi_in)
        self.assertIn("核对本步交付说明 `docs/delivery/3.1.json`", vi_in[0].read_text(encoding="utf-8"))

        new_main = self._git_out(self.repo, ["rev-parse", "origin/main"])
        self.assertEqual(int(self._git_out(self.repo, ["rev-list", "--count", f"{base_sha}..{new_main}"])), 2)
        merged_note = json.loads(self._git_out(self.repo, ["show", f"{new_main}:docs/delivery/3.1.json"]))
        self.assertEqual(merged_note["step"], "3.1")
        self.assertEqual(merged_note["format"], "baton-delivery/1")

    def test_open_user_decision_gate_halts_with_exit_10(self):
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.start_new(mode="run")
        self.assertEqual(rc, EXIT_CODE_GATE)
        st = load_validated_state((self.runs_root / "latest").resolve() / "state.json")
        self.assertEqual(st["status"], "HALTED_FOR_USER")
        self.assertEqual(st["halt_code"], "QUEUE_GATE_OPEN")
        self.assertTrue(((self.runs_root / "latest").resolve() / "HALTED.md").is_file())

    def test_dry_run_step_zero_side_effects_and_no_ticket(self):
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "c1",
                    "status": "SUCCESS",
                    "response": "ready",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "请只读输出 3.0 方案。",
                        "escalation_reason": "",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "c2",
                    "status": "SUCCESS",
                    "response": "# 3.0 方案正文\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "c3",
                    "status": "SUCCESS",
                    "response": "reviewed",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [
                            {
                                "severity": "NON_BLOCKING",
                                "title": "观察建议",
                                "location": "coverage.md",
                                "detail": "可在复盘时统计总格数",
                            }
                        ],
                        "review_markdown": "# 方案审查通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.start_new(mode="dry-run-step", target_step_id="3.0")
        self.assertEqual(rc, EXIT_CODE_OK)
        self.assertEqual(len(self.ticket_calls), 0, "R1：试运行绝不建单")
        self.assertEqual(len(self.backup_calls), 0, "试运行不执行正式备份")
        run_dir = (self.runs_root / "latest").resolve()
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["status"], "DRY_RUN_DONE")
        self.assertTrue((run_dir / "observations.md").is_file())

    def test_full_step_with_plan_revise_suite_fail_fix_loop_and_merge(self):
        # 将前置门禁改为 RESOLVED 并移除 3.0，直接跑 3.1 -> milestone-3(OPEN)
        q = {
            "schema_version": 1,
            "items": [
                {"id": "gate-stage-2-retro", "kind": "USER_DECISION_GATE", "title": "门禁", "status": "RESOLVED"},
                {"id": "3.1", "kind": "PLAN_STEP", "title": "执行记录"},
                {"id": "milestone-3", "kind": "MILESTONE_GATE", "title": "阶段 3 里程碑", "status": "OPEN"},
            ],
        }
        (self.repo / "docs/process/pipeline-queue.json").write_text(json.dumps(q, ensure_ascii=False) + "\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "resolve gate for test"])
        self._git(self.repo, ["push", "origin", "main"])
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        self.fail_first_suite = True
        self._write_fake_calls([
            # 1. GEN_PLAN_PROMPT
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "g1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "请输出 3.1 方案。",
                        "escalation_reason": "",
                    },
                },
            },
            # 2. DRAFT_PLAN r1
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "d1",
                    "status": "SUCCESS",
                    "response": "# 3.1 方案 v1\n\n## 与提示不一致之处\n无\n",
                },
            },
            # 3. REVIEW_PLAN r1 -> REVISE (带 BLOCKING)
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "rv1",
                    "status": "SUCCESS",
                    "response": "revise",
                    "structured_output": {
                        "verdict": "REVISE",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [
                            {"severity": "BLOCKING", "title": "漏反例", "location": "方案第3节", "detail": "补充反例测试"}
                        ],
                        "review_markdown": "# 需补反例\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            # 4. DRAFT_PLAN r2
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "d2",
                    "status": "SUCCESS",
                    "response": "# 3.1 方案 v2（已补反例）\n\n## 与提示不一致之处\n无\n",
                },
            },
            # 5. REVIEW_PLAN r2 -> PASS
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "rv2",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 方案通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            # 6. GEN_IMPL_PROMPT
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gi1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [
                            {"id": "sg1", "title": "实现执行记录", "prompt_markdown": "在分支实现 3.1 并推送。"}
                        ],
                    },
                },
            },
            # 7. IMPLEMENT s1（提交并推送 1 个提交）
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/ExecRecord.java": "class ExecRecord { int v = 1; }\n"},
                    "commits": ["feat(link): 实现单环节执行记录 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {
                    "conversation_id": "im1",
                    "status": "SUCCESS",
                    "response": "已提交推送。\n\n## 与方案不一致之处\n无\n",
                },
            },
            # 此时 VERIFY_SUITE r0 将失败，自动生成修正子目标进入 FIX_LOOP r1：
            # 8. FIX_LOOP r1 s1（追加新提交并推送）
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/ExecRecord.java": "class ExecRecord { int v = 2; }\n"},
                    "commits": ["fix(link): 修复全套验证失败项 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {
                    "conversation_id": "fx1",
                    "status": "SUCCESS",
                    "response": "已追加修复提交。\n\n## 与方案不一致之处\n无\n",
                },
            },
            # 此时 VERIFY_SUITE r1 通过，进入 VERIFY_IMPL r1：
            # 9. VERIFY_IMPL r1 -> PASS
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "vi1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [
                            {"severity": "NON_BLOCKING", "title": "日志清晰", "location": "ExecRecord.java", "detail": "可留复盘参考"}
                        ],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])

        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.start_new(mode="run")
        # 3.1 完整合入后遇到 milestone-3 (OPEN) 正常停驻返回 EXIT_CODE_GATE (10)
        self.assertEqual(rc, EXIT_CODE_GATE)
        self.assertEqual(len(self.ticket_calls), 1)
        self.assertEqual(len(self.backup_calls), 1)
        self.assertEqual(self.merge3_calls, ["3.1"])

        # 验证 main 已快进包含 2 个提交，且远端与本地 step-3.1 已删除
        new_main = self._git_out(self.repo, ["rev-parse", "main"])
        rem_main = self._git_out(self.repo, ["rev-parse", "origin/main"])
        self.assertEqual(new_main, rem_main)
        cnt = int(self._git_out(self.repo, ["rev-list", "--count", f"{base_sha}..{new_main}"]))
        self.assertEqual(cnt, 2)
        ls_step = self._git_out(self.repo, ["ls-remote", "--heads", "origin", "step-3.1"])
        self.assertEqual(ls_step, "")

        # 验证 MERGE_STAGE_3 完成后已向跨运行完成台账追加 3.1 记录
        ledger = load_completed_steps_ledger(self.cfg.completed_ledger_path)
        self.assertIn("3.1", ledger)
        self.assertEqual(ledger["3.1"][-1]["merged_sha"], new_main)
        self.assertEqual(ledger["3.1"][-1]["req_code"], "REQ-TEST-001")

    def test_resume_rejects_mismatched_anchors_and_merge_rejects_sha_mismatch(self):
        # 构造一个处于 IMPLEMENT 阶段已停机的运行目录
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/A.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/A.java").write_text("class A {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: step 3.1 part 1"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        sha1 = self._git_out(step_wt, ["rev-parse", "HEAD"])

        # 反例 A：MERGE_STAGE_1 中 suite_sha != verified_sha 必须拒绝快进合入
        with self.assertRaises(PipelineHaltError) as c_m1:
            run_merge_stage_1(
                self.cfg,
                step_id="3.1",
                base_main_sha=base_sha,
                suite_sha=base_sha,
                verified_sha=sha1,
                allow_paths=(),
                step_dir=self.tmp_root / "m1",
                capture_db=False,
            )
        self.assertEqual(c_m1.exception.code, "MERGE_SUITE_VERIFIED_SHA_MISMATCH")

        # 写入断点 state.json
        run_dir = self.runs_root / "20261216-150000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        state = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "IMPLEMENT",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 2,
            "req_code": "REQ-TEST-001",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": sha1,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 5,
            "halt_code": "AGY_CALL_FAILED_AFTER_RETRY",
            "halt_reason": "network blip",
            "updated_at": "2026-12-16T15:00:00",
        }
        save_validated_state(run_dir / "state.json", state)
        orig_state_bytes = (run_dir / "state.json").read_bytes()

        engine = PipelineEngine(self.cfg, self._make_deps())

        # 反例 B：步骤工作树存在脏文件 -> 拒绝续跑，state.json 逐字节不变
        (step_wt / "dirty.txt").write_text("dirty", encoding="utf-8")
        err_dirty = io.StringIO()
        with contextlib.redirect_stderr(err_dirty):
            rc_dirty = engine.resume("latest")
        self.assertEqual(rc_dirty, EXIT_CODE_HALT)
        self.assertIn("RESUME_STEP_WORKTREE_DIRTY", err_dirty.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)
        (step_wt / "dirty.txt").unlink()

        # 反例 C：步骤工作树存在未推送本地提交（与 prev_branch_anchor_sha 不一致）-> 拒绝续跑，state.json 逐字节不变
        (step_wt / "server/src/main/java/A.java").write_text("class A { int x = 2; }\n", encoding="utf-8")
        self._git(step_wt, ["commit", "-am", "feat: unpushed 3.1"])
        err_mismatch = io.StringIO()
        with contextlib.redirect_stderr(err_mismatch):
            rc_mismatch = engine.resume("latest")
        self.assertEqual(rc_mismatch, EXIT_CODE_HALT)
        self.assertIn("RESUME_ANCHOR_MISMATCH", err_mismatch.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)

    def test_merge_stage_2_and_3_resume_require_baseline_and_enforce_pid_change(self):
        # 先把前置门禁置为 RESOLVED，并在 main 上构造已快进合入的提交（模拟 MERGE_STAGE_1 已完成，origin/main == verified_sha）
        self._write_queue(gate_status="RESOLVED")
        self._git(self.repo, ["commit", "-am", "resolve gate"])
        self._git(self.repo, ["push", "origin", "main"])
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        (self.repo / "server/src/main/java/Merged31.java").parent.mkdir(parents=True, exist_ok=True)
        (self.repo / "server/src/main/java/Merged31.java").write_text("class Merged31 {}\n", encoding="utf-8")
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "feat: merged step 3.1"])
        self._git(self.repo, ["push", "origin", "main"])
        verified_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        run_dir = self.runs_root / "20261216-160000"
        step_dir = run_dir / "steps" / "3.1"
        step_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")

        def _base_merge_state(phase: str, pre_pid):
            return {
                "schema_version": 1,
                "run_id": run_dir.name,
                "mode": "step",
                "status": "HALTED_FOR_USER",
                "step_id": "3.1",
                "phase": phase,
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 1,
                "subgoal_total": 1,
                "req_code": "REQ-TEST-301",
                "base_main_sha": base_sha,
                "prev_branch_anchor_sha": verified_sha,
                "suite_sha": verified_sha,
                "verified_sha": verified_sha,
                "pre_restart_pid": pre_pid,
                "declared_db_delta": None,
                "completed_steps": [],
                "halt_category": 5,
                "halt_code": "PREV_ERR",
                "halt_reason": "interrupted",
                "updated_at": "2026-12-16T16:00:00",
            }

        # 1. 反例：删除 08-pre-restart-db.json 基线文件后从 MERGE_STAGE_3 续跑 -> 第 7 类停机
        pre_db_file = step_dir / "08-pre-restart-db.json"
        if pre_db_file.exists():
            pre_db_file.unlink()
        save_validated_state(run_dir / "state.json", _base_merge_state("MERGE_STAGE_3", 11111))
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc_no_db = engine.resume("latest")
        self.assertEqual(rc_no_db, EXIT_CODE_HALT)
        st_no_db = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_no_db["halt_category"], 7)
        self.assertEqual(st_no_db["halt_code"], "MERGE_STAGE3_MISSING_PRE_RESTART_DB")

        # 2a. 反例：去掉 pre_restart_pid（置为 None）后从 MERGE_STAGE_2 续跑 -> 第 7 类停机
        save_validated_state(run_dir / "state.json", _base_merge_state("MERGE_STAGE_2", None))
        rc_no_pid = engine.resume("latest")
        self.assertEqual(rc_no_pid, EXIT_CODE_HALT)
        st_no_pid = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_no_pid["halt_category"], 7)
        self.assertEqual(st_no_pid["halt_code"], "MERGE_STAGE2_MISSING_PRE_RESTART_PID")

        # 2b. 反例：从 state.json 中直接删掉 pre_restart_pid 键本身后续跑 -> 白名单拒绝（第 7 类 STATE_KEYS_MISSING）
        raw_missing_key = _base_merge_state("MERGE_STAGE_2", 11111)
        del raw_missing_key["pre_restart_pid"]
        (run_dir / "state.json").write_text(json.dumps(raw_missing_key), encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as c_key:
            engine.resume("latest")
        self.assertEqual(c_key.exception.category, 7)
        self.assertEqual(c_key.exception.code, "STATE_KEYS_MISSING")

        # 3a. 证明续跑时“重启后进程号必须不同”确实被执行：若重启后仍返回原 PID 11111 -> SERVICE_PID_UNCHANGED_AFTER_RESTART
        pre_db_file.write_text(json.dumps(self.fake_db_snap), encoding="utf-8")
        save_validated_state(run_dir / "state.json", _base_merge_state("MERGE_STAGE_2", 11111))
        deps_same_pid = self._make_deps()
        deps_same_pid.merge_stage_2_fn = lambda cfg, pre_pid, sdir: 11111
        engine_same_pid = PipelineEngine(self.cfg, deps_same_pid)
        rc_same_pid = engine_same_pid.resume("latest")
        self.assertEqual(rc_same_pid, EXIT_CODE_HALT)
        st_same_pid = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_same_pid["halt_code"], "SERVICE_PID_UNCHANGED_AFTER_RESTART")

        # 3b. 正例：pre_restart_pid=11111 且 08-pre-restart-db.json 齐全，重启后返回新 PID 22222 -> 正常续跑完成
        save_validated_state(run_dir / "state.json", _base_merge_state("MERGE_STAGE_2", 11111))
        self.merge2_calls.clear()
        self.merge3_calls.clear()
        engine_ok = PipelineEngine(self.cfg, self._make_deps())
        rc_ok = engine_ok.resume("latest")
        self.assertEqual(rc_ok, EXIT_CODE_OK)
        self.assertEqual(self.merge2_calls, [11111])
        self.assertEqual(self.merge3_calls, ["3.1"])
        st_ok = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_ok["status"], "COMPLETED")
        self.assertEqual(st_ok["phase"], "COMPLETED")

    def test_merge_stage_1_cleanup_verification_catches_remote_worktree_and_local_branch(self):
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/CleanCheck.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/CleanCheck.java").write_text("class CleanCheck {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: step 3.1 cleanup test"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        sha1 = self._git_out(step_wt, ["rev-parse", "HEAD"])
        prepare_detached_worktree(self.repo, "suite-3.1", sha1)
        prepare_detached_worktree(self.repo, "review-verify", sha1)

        # 反例 1：在裸仓库挂钩子，当 main 推送完成后把远端分支 step-3.1 改名，使随后的远端删除失败 -> 第 4 类停机
        hook_path = self.bare_remote / "hooks" / "post-receive"
        hook_path.write_text(
            "#!/bin/sh\n"
            "while read oldrev newrev refname; do\n"
            "  if [ \"$refname\" = \"refs/heads/main\" ]; then\n"
            "    git branch -m step-3.1 step-3.1-renamed 2>/dev/null || true\n"
            "  fi\n"
            "done\n",
            encoding="utf-8",
        )
        os.chmod(hook_path, 0o755)

        with self.assertRaises(PipelineHaltError) as c_del:
            run_merge_stage_1(
                self.cfg,
                step_id="3.1",
                base_main_sha=base_sha,
                suite_sha=sha1,
                verified_sha=sha1,
                allow_paths=(),
                step_dir=self.tmp_root / "m1-cleanup-fail",
                capture_db=False,
            )
        self.assertEqual(c_del.exception.category, 4)
        self.assertEqual(c_del.exception.code, "MERGE_CLEANUP_REMOTE_DELETE_FAILED")
        hook_path.unlink()

        # 反例 2：远端仍残留 step-3.1（把改名的分支改回 step-3.1）-> verify_merge_stage1_cleanup 判第 4 类停机
        self._git(self.bare_remote, ["branch", "-m", "step-3.1-renamed", "step-3.1"])
        with self.assertRaises(PipelineHaltError) as c_rem:
            verify_merge_stage1_cleanup(self.repo, self.cfg.worktrees_dir, "3.1")
        self.assertEqual(c_rem.exception.category, 4)
        self.assertEqual(c_rem.exception.code, "MERGE_CLEANUP_REMOTE_BRANCH_REMAINS")
        self._git(self.bare_remote, ["branch", "-D", "step-3.1"])

        # 反例 3：工作树 review-verify 残留 -> 判第 4 类停机
        prepare_detached_worktree(self.repo, "review-verify", sha1)
        with self.assertRaises(PipelineHaltError) as c_wt:
            verify_merge_stage1_cleanup(self.repo, self.cfg.worktrees_dir, "3.1")
        self.assertEqual(c_wt.exception.category, 4)
        self.assertEqual(c_wt.exception.code, "MERGE_CLEANUP_WORKTREE_REMAINS")
        remove_worktree_if_exists(self.repo, self.cfg.worktrees_dir / "review-verify", force=True)

        # 反例 4：本地分支 step-3.1 残留 -> 判第 4 类停机
        self._git(self.repo, ["branch", "step-3.1", sha1])
        with self.assertRaises(PipelineHaltError) as c_loc:
            verify_merge_stage1_cleanup(self.repo, self.cfg.worktrees_dir, "3.1")
        self.assertEqual(c_loc.exception.category, 4)
        self.assertEqual(c_loc.exception.code, "MERGE_CLEANUP_LOCAL_BRANCH_REMAINS")
        self._git(self.repo, ["branch", "-D", "step-3.1"])

        # 正例：三项全部清空后核对通过
        verify_merge_stage1_cleanup(self.repo, self.cfg.worktrees_dir, "3.1")

    def test_merge_stage_1_push_main_multi_retry_recovery_and_exhaustion(self):
        """DEC-20261230-01：MERGE_STAGE_1 推送 main 支持多轮重试恢复，耗尽 retry_git_max_retries 后抛第 5 类 PUSH_MAIN_FAILED。"""
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/PushRetry.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/PushRetry.java").write_text("class PushRetry {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: step 3.1 push retry test"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        sha1 = self._git_out(step_wt, ["rev-parse", "HEAD"])

        # 1. 反例：连续 1 + 3 = 4 次推送全部失败 -> 抛 PUSH_MAIN_FAILED（随后重置本地 main 到 base_sha 再测正例）
        cfg_r3 = PipelineConfig(
            repo_root=self.repo,
            runs_root=self.runs_root,
            agy_bin=str(FAKE_AGY_PATH),
            retry_model_delay_sec=0.01,
            retry_git_delay_sec=0.005,
            retry_git_max_retries=3,
            enable_osascript=False,
        )
        orig_run = subprocess.run
        push_fail_calls = {"n": 0}

        def _always_fail_push_main(cmd, *args, **kwargs):
            if isinstance(cmd, list) and cmd[-3:] == ["push", "origin", "main"]:
                push_fail_calls["n"] += 1
                return subprocess.CompletedProcess(
                    cmd, 128, stdout="ssh: connect to host github.com port 22: Undefined error: 0\n", stderr=""
                )
            return orig_run(cmd, *args, **kwargs)

        with mock.patch("auto_pipeline.merger.subprocess.run", side_effect=_always_fail_push_main):
            with self.assertRaises(PipelineHaltError) as ctx_pf:
                run_merge_stage_1(
                    cfg_r3,
                    step_id="3.1",
                    base_main_sha=base_sha,
                    suite_sha=sha1,
                    verified_sha=sha1,
                    allow_paths=(),
                    step_dir=self.tmp_root / "m1-push-exhaust",
                    capture_db=False,
                )
        self.assertEqual(ctx_pf.exception.category, 5)
        self.assertEqual(ctx_pf.exception.code, "PUSH_MAIN_FAILED")
        self.assertEqual(push_fail_calls["n"], 4)

        # 恢复本地 main 至 base_sha，测试前 3 次失败、第 4 次（第 3 次重试）推送恢复成功
        self._git(self.repo, ["reset", "--hard", base_sha])
        push_recover_calls = {"n": 0}

        def _flaky_push_main(cmd, *args, **kwargs):
            if isinstance(cmd, list) and cmd[-3:] == ["push", "origin", "main"]:
                push_recover_calls["n"] += 1
                if push_recover_calls["n"] <= 3:
                    return subprocess.CompletedProcess(
                        cmd, 128, stdout="ssh: connect to host github.com port 22: Undefined error: 0\n", stderr=""
                    )
            return orig_run(cmd, *args, **kwargs)

        with mock.patch("auto_pipeline.merger.subprocess.run", side_effect=_flaky_push_main):
            merged_sha, _ = run_merge_stage_1(
                cfg_r3,
                step_id="3.1",
                base_main_sha=base_sha,
                suite_sha=sha1,
                verified_sha=sha1,
                allow_paths=(),
                step_dir=self.tmp_root / "m1-push-ok",
                capture_db=False,
            )
        self.assertEqual(merged_sha, sha1)
        self.assertEqual(push_recover_calls["n"], 4)
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "origin/main"]), sha1)

    def test_completed_ledger_skip_bad_ledger_and_block_new_run_beside_unfinished(self):
        # 准备门禁全部 RESOLVED 的队列（3.0 -> 3.1 -> milestone-3 RESOLVED），以便无需调用模型即可走完跳过流程
        q = {
            "schema_version": 1,
            "items": [
                {"id": "gate-stage-2-retro", "kind": "USER_DECISION_GATE", "title": "门禁", "status": "RESOLVED"},
                {"id": "3.0", "kind": "PLAN_STEP", "title": "用例设计", "allow_paths": ["docs/tests/**"]},
                {"id": "3.1", "kind": "PLAN_STEP", "title": "执行记录"},
                {"id": "milestone-3", "kind": "MILESTONE_GATE", "title": "阶段 3 里程碑", "status": "RESOLVED"},
            ],
        }
        (self.repo / "docs/process/pipeline-queue.json").write_text(json.dumps(q, ensure_ascii=False) + "\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "resolve all gates for ledger test"])
        self._git(self.repo, ["push", "origin", "main"])
        main_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        # 预先放两个不影响新开的历史运行目录：一个试运行（即使处于 HALTED_FOR_USER）和一个已 COMPLETED 的正式运行
        dry_dir = self.runs_root / "20261216-090000-dryrun-3.0"
        dry_dir.mkdir(parents=True)
        save_validated_state(
            dry_dir / "state.json",
            {
                "schema_version": 1,
                "run_id": dry_dir.name,
                "mode": "dry-run-step",
                "status": "HALTED_FOR_USER",
                "step_id": "3.0",
                "phase": "REVIEW_PLAN",
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 0,
                "subgoal_total": 0,
                "req_code": None,
                "base_main_sha": main_sha,
                "prev_branch_anchor_sha": main_sha,
                "suite_sha": None,
                "verified_sha": None,
                "pre_restart_pid": None,
                "declared_db_delta": None,
                "completed_steps": [],
                "halt_category": 2,
                "halt_code": "ESCALATE_TO_USER",
                "halt_reason": "dry run escalated",
                "updated_at": "2026-12-16T09:00:00",
            },
        )
        done_dir = self.runs_root / "20261216-093000"
        done_dir.mkdir(parents=True)
        save_validated_state(
            done_dir / "state.json",
            {
                "schema_version": 1,
                "run_id": done_dir.name,
                "mode": "step",
                "status": "COMPLETED",
                "step_id": "3.0",
                "phase": "COMPLETED",
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 1,
                "subgoal_total": 1,
                "req_code": "REQ-OLD-300",
                "base_main_sha": main_sha,
                "prev_branch_anchor_sha": main_sha,
                "suite_sha": main_sha,
                "verified_sha": main_sha,
                "pre_restart_pid": 10000,
                "declared_db_delta": None,
                "completed_steps": ["3.0"],
                "halt_category": None,
                "halt_code": None,
                "halt_reason": None,
                "updated_at": "2026-12-16T09:30:00",
            },
        )

        # 1 & 5. 正例：只有试运行和已完成运行时 --run 正常开始；台账已记录 3.0、3.1 且 merged_sha 在 origin/main 上 -> 全部跳过且不建单
        append_completed_step_ledger(
            self.cfg.completed_ledger_path,
            step_id="3.0",
            merged_sha=main_sha,
            run_id="20261216-093000",
            req_code="REQ-OLD-300",
        )
        append_completed_step_ledger(
            self.cfg.completed_ledger_path,
            step_id="3.1",
            merged_sha=main_sha,
            run_id="20261216-094000",
            req_code="REQ-OLD-301",
        )
        self.ticket_calls.clear()
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc_skip = engine.start_new(mode="run")
        self.assertEqual(rc_skip, EXIT_CODE_OK)
        self.assertEqual(len(self.ticket_calls), 0, "已记入完成台账的步骤必须跳过，严禁重复建单")
        skip_run_dir = (self.runs_root / "latest").resolve()
        skip_log = (skip_run_dir / "pipeline.log").read_text(encoding="utf-8")
        self.assertIn("步骤 3.0 已在跨运行完成台账中记录", skip_log)
        self.assertIn("步骤 3.1 已在跨运行完成台账中记录", skip_log)
        skip_st = load_validated_state(skip_run_dir / "state.json")
        self.assertEqual(skip_st["status"], "COMPLETED")

        # 2. 反例：台账记录的 merged_sha 不在 origin/main 上 -> 第 7 类判停（不建单），产生一个 HALTED_FOR_USER 运行
        self._git(self.repo, ["checkout", "-b", "unmerged-side"])
        self._git(self.repo, ["commit", "--allow-empty", "-m", "orphan commit not on main"])
        orphan_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        self._git(self.repo, ["checkout", "main"])

        self.cfg.completed_ledger_path.unlink()
        append_completed_step_ledger(
            self.cfg.completed_ledger_path,
            step_id="3.0",
            merged_sha=orphan_sha,
            run_id="old-bad",
            req_code="REQ-BAD-300",
        )
        rc_not_anc = engine.start_new(mode="run")
        self.assertEqual(rc_not_anc, EXIT_CODE_HALT)
        self.assertEqual(len(self.ticket_calls), 0)
        halted_run_dir = (self.runs_root / "latest").resolve()
        st_not_anc = load_validated_state(halted_run_dir / "state.json")
        self.assertEqual(st_not_anc["status"], "HALTED_FOR_USER")
        self.assertEqual(st_not_anc["halt_category"], 7)
        self.assertEqual(st_not_anc["halt_code"], "LEDGER_MERGED_SHA_NOT_IN_MAIN")

        # 4. 反例：此时 runs_root 下存在上述 HALTED_FOR_USER 的正式运行 -> 新开 --run 与 --step 均被拒绝（退出码 20，提示 --resume <运行目录>）
        existing_dirs_before = sorted(p.name for p in self.runs_root.iterdir() if p.is_dir() and not p.is_symlink())
        stderr_run = io.StringIO()
        with contextlib.redirect_stderr(stderr_run):
            rc_block_run = auto_pipeline_cli.main([
                "--run",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc_block_run, EXIT_CODE_HALT)
        self.assertIn(f"--resume {halted_run_dir}", stderr_run.getvalue())

        stderr_step = io.StringIO()
        with contextlib.redirect_stderr(stderr_step):
            rc_block_step = auto_pipeline_cli.main([
                "--step",
                "3.1",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc_block_step, EXIT_CODE_HALT)
        self.assertIn(f"--resume {halted_run_dir}", stderr_step.getvalue())
        existing_dirs_after = sorted(p.name for p in self.runs_root.iterdir() if p.is_dir() and not p.is_symlink())
        self.assertEqual(existing_dirs_before, existing_dirs_after, "被拒绝新开时不得创建新运行目录")

        # 把上述停机运行标为 COMPLETED 以便继续测试台账坏行
        st_not_anc["status"] = "COMPLETED"
        st_not_anc["phase"] = "COMPLETED"
        save_validated_state(halted_run_dir / "state.json", st_not_anc)

        # 3a. 反例：台账存在 JSON 坏行 -> 第 7 类判停
        self.cfg.completed_ledger_path.write_text('{"step_id":"3.0","merged_sha":\n', encoding="utf-8")
        rc_corrupt = engine.start_new(mode="run")
        self.assertEqual(rc_corrupt, EXIT_CODE_HALT)
        corrupt_dir = (self.runs_root / "latest").resolve()
        st_corrupt = load_validated_state(corrupt_dir / "state.json")
        self.assertEqual(st_corrupt["halt_category"], 7)
        self.assertEqual(st_corrupt["halt_code"], "LEDGER_LINE_JSON_INVALID")
        st_corrupt["status"] = "COMPLETED"
        st_corrupt["phase"] = "COMPLETED"
        save_validated_state(corrupt_dir / "state.json", st_corrupt)

        # 3b. 反例：台账某行缺必填字段（如缺 req_code）-> 第 7 类判停
        self.cfg.completed_ledger_path.write_text(
            json.dumps({"step_id": "3.0", "merged_sha": main_sha, "run_id": "r1", "completed_at": "2026-12-16T10:00:00"}) + "\n",
            encoding="utf-8",
        )
        rc_missing_f = engine.start_new(mode="run")
        self.assertEqual(rc_missing_f, EXIT_CODE_HALT)
        miss_dir = (self.runs_root / "latest").resolve()
        st_miss = load_validated_state(miss_dir / "state.json")
        self.assertEqual(st_miss["halt_category"], 7)
        self.assertEqual(st_miss["halt_code"], "LEDGER_LINE_MISSING_FIELDS")

    def _prepare_resolved_gate_for_3_1(self) -> str:
        self._write_queue(gate_status="RESOLVED")
        self._git(self.repo, ["commit", "-am", "resolve gate for escalation tests"])
        self._git(self.repo, ["push", "origin", "main"])
        return self._git_out(self.repo, ["rev-parse", "HEAD"])

    def _run_step_3_1_until_plan_escalation(self, engine: PipelineEngine, *, needs_spec: bool = False) -> pathlib.Path:
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-g1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "请输出 3.1 第一阶段方案。",
                        "escalation_reason": "",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-d1",
                    "status": "SUCCESS",
                    "response": "# 3.1 第 1 轮方案\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-rv1",
                    "status": "SUCCESS",
                    "response": "escalate",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": needs_spec,
                        "needs_product_decision": not needs_spec,
                        "findings": [
                            {
                                "severity": "BLOCKING",
                                "title": "R1阻塞返工项",
                                "location": "方案第2节",
                                "detail": "BLOCKING_MARKER_FROM_R1_REVIEW",
                            }
                        ],
                        "review_markdown": "# 第 1 轮审查上报（含 Q1 裁决与 BLOCKING_MARKER_FROM_R1_REVIEW）\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc = engine.start_new(mode="step", target_step_id="3.1")
        self.assertEqual(rc, EXIT_CODE_HALT)
        run_dir = (self.runs_root / "latest").resolve()
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["status"], "HALTED_FOR_USER")
        self.assertEqual(st["phase"], "REVIEW_PLAN")
        self.assertEqual(st["halt_category"], 1 if needs_spec else 2)
        self.assertEqual(st["plan_fix_round"], 0)
        return run_dir

    def test_escalation_unanswered_resume_rejected(self):
        self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)

        # main 未合入答复（origin/main == base_main_sha）时续跑 -> 拒绝，代码 RESUME_ESCALATION_UNANSWERED，退出码 20，且 state.json 与 HALTED.md 不变
        orig_state_bytes = (run_dir / "state.json").read_bytes()
        orig_halted_bytes = (run_dir / "HALTED.md").read_bytes()
        err_unans = io.StringIO()
        with contextlib.redirect_stderr(err_unans):
            rc_unans = engine.resume("latest")
        self.assertEqual(rc_unans, EXIT_CODE_HALT)
        self.assertIn("RESUME_ESCALATION_UNANSWERED", err_unans.getvalue())
        self.assertIn("docs/process/decisions.md", err_unans.getvalue())
        self.assertIn("main", err_unans.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)
        self.assertEqual((run_dir / "HALTED.md").read_bytes(), orig_halted_bytes)

        # 类别 1（需要修改规范）未合入时同样拒绝续跑且 state.json 不变
        st_unans = load_validated_state(run_dir / "state.json")
        st_unans["halt_category"] = 1
        save_validated_state(run_dir / "state.json", st_unans)
        orig_cat1_bytes = (run_dir / "state.json").read_bytes()
        err_cat1 = io.StringIO()
        with contextlib.redirect_stderr(err_cat1):
            rc_cat1 = engine.resume("latest")
        self.assertEqual(rc_cat1, EXIT_CODE_HALT)
        self.assertIn("RESUME_ESCALATION_UNANSWERED", err_cat1.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_cat1_bytes)

    def test_escalation_post_impl_resume_rejected(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        run_dir = self.runs_root / "20261216-190000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")

        for phase_name, cat in (("IMPLEMENT", 2), ("VERIFY_IMPL", 1)):
            st = {
                "schema_version": 1,
                "run_id": run_dir.name,
                "mode": "step",
                "status": "HALTED_FOR_USER",
                "step_id": "3.1",
                "phase": phase_name,
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 0,
                "subgoal_total": 1,
                "req_code": "REQ-TEST-310",
                "base_main_sha": base_sha,
                "prev_branch_anchor_sha": base_sha,
                "suite_sha": base_sha if phase_name == "VERIFY_IMPL" else None,
                "verified_sha": None,
                "pre_restart_pid": None,
                "declared_db_delta": None,
                "completed_steps": [],
                "halt_category": cat,
                "halt_code": "ESCALATE_TO_USER",
                "halt_reason": "post impl escalation",
                "updated_at": "2026-12-16T19:00:00",
            }
            save_validated_state(run_dir / "state.json", st)
            orig_st_bytes = (run_dir / "state.json").read_bytes()
            engine = PipelineEngine(self.cfg, self._make_deps())
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc = engine.resume("latest")
            self.assertEqual(rc, EXIT_CODE_HALT)
            self.assertIn("RESUME_ESCALATION_POST_IMPL", err_buf.getvalue())
            self.assertIn("--abandon", err_buf.getvalue())
            self.assertEqual((run_dir / "state.json").read_bytes(), orig_st_bytes)

        # 即使把决定合入了 main，实施及之后阶段的上报运行依然拒绝续跑并提示 --abandon，且 state.json 不变
        orig_st2_bytes = (run_dir / "state.json").read_bytes()
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-TEST\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "add decision on main"])
        self._git(self.repo, ["push", "origin", "main"])
        err_buf2 = io.StringIO()
        with contextlib.redirect_stderr(err_buf2):
            rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_HALT)
        self.assertIn("RESUME_ESCALATION_POST_IMPL", err_buf2.getvalue())
        self.assertIn("--abandon", err_buf2.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_st2_bytes)

    def test_escalation_answered_resume_writes_r2_attaches_r1_review_and_preserves_r1(self):
        self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)
        step_dir = run_dir / "steps" / "3.1"

        r1_files = [
            "01-plan-prompt.md",
            "02-draft-plan-r1.in.md",
            "02-draft-plan-r1.out.json",
            "02-draft-plan-r1.meta.json",
            "02-plan-r1.md",
            "03-review-plan-r1.in.md",
            "03-review-plan-r1.out.json",
            "03-review-plan-r1.meta.json",
            "03-review-plan-r1.md",
        ]
        r1_snapshots = {name: (step_dir / name).read_bytes() for name in r1_files}

        # 用户将决定写入 decisions.md 并合入 main
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-3.1\n按 B 执行。\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): record 3.1 decision"])
        self._git(self.repo, ["push", "origin", "main"])

        # 续跑：写出 02-plan-r2.md -> 03-review-plan-r2.md(PASS) -> 实施合入完成
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-d2",
                    "status": "SUCCESS",
                    "response": "# 3.1 第 2 轮方案（已落实决定与第 1 轮阻塞项）\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-rv2",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 第 2 轮审查通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-gi1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [
                            {"id": "sg1", "title": "实现 3.1", "prompt_markdown": "实现 3.1 并提交推送。"}
                        ],
                    },
                },
            },
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/ExecAfterEsc.java": "class ExecAfterEsc {}\n"},
                    "commits": ["feat(link): 实现 3.1 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {
                    "conversation_id": "esc-im1",
                    "status": "SUCCESS",
                    "response": "完成提交。\n\n## 与方案不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "esc-vi1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc_res = engine.resume("latest")
        self.assertEqual(rc_res, EXIT_CODE_OK)
        st_done = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_done["status"], "COMPLETED")
        self.assertEqual(st_done["plan_fix_round"], 0)

        # 验证写出 02-plan-r2.md 与 03-review-plan-r2.md，且提示中附上了 03-review-plan-r1.md 与 decisions.md 要求
        self.assertTrue((step_dir / "02-plan-r2.md").is_file())
        self.assertTrue((step_dir / "03-review-plan-r2.md").is_file())
        draft_r2_in = (step_dir / "02-draft-plan-r2.in.md").read_text(encoding="utf-8")
        self.assertIn("BLOCKING_MARKER_FROM_R1_REVIEW", draft_r2_in)
        self.assertIn("`docs/process/decisions.md` 中凡是针对本步的决定，必须照办；审查时，凡违反这些决定的，判为阻塞项。", draft_r2_in)
        review_r2_in = (step_dir / "03-review-plan-r2.in.md").read_text(encoding="utf-8")
        self.assertIn("02-plan-r2.md", review_r2_in)
        self.assertIn("`docs/process/decisions.md` 中凡是针对本步的决定，必须照办；审查时，凡违反这些决定的，判为阻塞项。", review_r2_in)
        # 第 2 版起在上一版上修订：实施者拿到上一版方案；复审拿到上一版方案与上一轮审查意见
        self.assertIn(f"## 上一版方案（第 1 版）：`{step_dir / '02-plan-r1.md'}`", draft_r2_in)
        self.assertIn("## 本版改动清单", draft_r2_in)
        self.assertIn(f"- 上一版方案（第 `1` 版）：`{step_dir / '02-plan-r1.md'}`", review_r2_in)
        self.assertIn(f"- 上一轮审查意见（第 `1` 轮）：`{step_dir / '03-review-plan-r1.md'}`", review_r2_in)
        self.assertIn("上轮阻塞项落实情况", review_r2_in)
        self.assertIn("diff -u", review_r2_in)
        draft_r1_in = (step_dir / "02-draft-plan-r1.in.md").read_text(encoding="utf-8")
        review_r1_in = (step_dir / "03-review-plan-r1.in.md").read_text(encoding="utf-8")
        self.assertNotIn("上一版方案", draft_r1_in)
        self.assertNotIn("上一版方案", review_r1_in)
        self.assertNotIn("上轮阻塞项落实情况", review_r1_in)
        gen_impl_in = (step_dir / "04-gen-impl-prompt.in.md").read_text(encoding="utf-8")
        self.assertIn("02-plan-r2.md", gen_impl_in)
        self.assertIn("03-review-plan-r2.md", gen_impl_in)

        # 验证第 1 轮全部文件逐字节未改动
        for name, orig_bytes in r1_snapshots.items():
            self.assertEqual((step_dir / name).read_bytes(), orig_bytes, f"第 1 轮文件不应被覆盖: {name}")

    def test_plan_revise_limit_unaffected_by_escalation_resume(self):
        self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)
        step_dir = run_dir / "steps" / "3.1"

        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-3.1-LIMIT\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): answer escalation"])
        self._git(self.repo, ["push", "origin", "main"])

        def _revise_call(cid: str, marker: str):
            return {
                "mode": "ok",
                "envelope": {
                    "conversation_id": cid,
                    "status": "SUCCESS",
                    "response": "revise",
                    "structured_output": {
                        "verdict": "REVISE",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [{"severity": "BLOCKING", "title": marker, "location": "方案", "detail": marker}],
                        "review_markdown": f"# 判返工 {marker}\n\n## 与提示不一致之处\n无\n",
                    },
                },
            }

        def _draft_call(cid: str, round_no: int):
            return {
                "mode": "ok",
                "envelope": {
                    "conversation_id": cid,
                    "status": "SUCCESS",
                    "response": f"# 方案 r{round_no}\n\n## 与提示不一致之处\n无\n",
                },
            }

        # 上报续跑写出 r2；r2 REVISE (fix=1) -> r3；r3 REVISE (fix=2) -> r4；r4 REVISE (fix=3) -> r5；r5 REVISE -> 达上限 3 停下
        self.assertEqual(MAX_PLAN_FIX_ROUNDS, 3)
        self._write_fake_calls([
            _draft_call("d2", 2),
            _revise_call("rv2", "REV_FROM_R2"),
            _draft_call("d3", 3),
            _revise_call("rv3", "REV_FROM_R3"),
            _draft_call("d4", 4),
            _revise_call("rv4", "REV_FROM_R4"),
            _draft_call("d5", 5),
            _revise_call("rv5", "REV_FROM_R5"),
        ])
        rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["status"], "HALTED_FOR_USER")
        self.assertEqual(st["halt_category"], 3)
        self.assertEqual(st["halt_code"], "PLAN_FIX_ROUNDS_EXCEEDED")
        self.assertEqual(st["plan_fix_round"], 3)
        for r_idx in (1, 2, 3, 4, 5):
            self.assertTrue((step_dir / f"02-plan-r{r_idx}.md").is_file())
            self.assertTrue((step_dir / f"03-review-plan-r{r_idx}.md").is_file())
        self.assertFalse((step_dir / "02-plan-r6.md").exists())
        self.assertIn("REV_FROM_R2", (step_dir / "02-draft-plan-r3.in.md").read_text(encoding="utf-8"))
        self.assertIn("REV_FROM_R3", (step_dir / "02-draft-plan-r4.in.md").read_text(encoding="utf-8"))
        self.assertIn("REV_FROM_R4", (step_dir / "02-draft-plan-r5.in.md").read_text(encoding="utf-8"))

    def _build_halted_plan_rounds_exceeded_run(self, run_name: str, *, r3_verdict: str = "REVISE", drop_review_r3: bool = False):
        """手工搭出“修订 2 轮后第 3 版仍判 REVISE”停下的现场（类别 3、REVIEW_PLAN、plan_fix_round=2）。"""
        base_sha = self._prepare_resolved_gate_for_3_1()
        prepare_detached_worktree(self.repo, "review-ro", base_sha)
        prepare_step_worktree(self.repo, "3.1", base_sha)
        (self.runs_root / run_name / "steps" / "3.1").mkdir(parents=True)
        # 续跑时 engine 会把 latest 解析成真实路径（macOS 的 /tmp 是 /private/tmp 的软链），这里同样取真实路径，路径字符串才可比
        run_dir = (self.runs_root / run_name).resolve()
        step_dir = run_dir / "steps" / "3.1"
        os.symlink(run_dir.name, self.runs_root / "latest")
        (step_dir / "01-plan-prompt.md").write_text("请只读出 3.1 方案。\n", encoding="utf-8")
        for r in (1, 2, 3):
            (step_dir / f"02-plan-r{r}.md").write_text(f"# 3.1 方案 r{r}\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
            if r == 3 and drop_review_r3:
                continue
            verdict = r3_verdict if r == 3 else "REVISE"
            (step_dir / f"03-review-plan-r{r}.md").write_text(f"# 3.1 审查 r{r} REVIEW_R{r}_MARKER\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
            (step_dir / f"03-review-plan-r{r}.out.json").write_text(
                json.dumps({"status": "SUCCESS", "structured_output": {"verdict": verdict}}, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "REVIEW_PLAN",
            "plan_fix_round": 2,
            "impl_fix_round": 0,
            "subgoal_index": 0,
            "subgoal_total": 0,
            "req_code": "REQ-SIM-CAP",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": base_sha,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 3,
            "halt_code": "PLAN_FIX_ROUNDS_EXCEEDED",
            "halt_reason": "步骤 3.1 方案已修订 2 轮仍未通过审查",
            "updated_at": "2026-12-21T13:00:00",
        }
        save_validated_state(run_dir / "state.json", st)
        return base_sha, run_dir, step_dir

    def _advance_main_with_framework_commit(self, marker: str) -> str:
        (self.repo / "docs/design").mkdir(parents=True, exist_ok=True)
        (self.repo / "docs/design/auto-pipeline.md").write_text(f"# {marker}\n", encoding="utf-8")
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", f"fix(pipeline): {marker}"])
        self._git(self.repo, ["push", "origin", "main"])
        return self._git_out(self.repo, ["rev-parse", "HEAD"])

    def test_plan_rounds_exceeded_resumes_on_latest_version_after_cap_raised(self):
        """上限从 2 提到 3 并合入后续跑：在第 3 版上出第 4 版；第 4 版仍判 REVISE 时按新上限停下，再续跑被拒且不改 state。"""
        base_sha, run_dir, step_dir = self._build_halted_plan_rounds_exceeded_run("20261221-130000-cap")
        snapshots = {p.name: p.read_bytes() for p in step_dir.iterdir() if p.is_file()}
        new_main = self._advance_main_with_framework_commit("raise plan fix cap to 3")
        self.assertNotEqual(base_sha, new_main)
        self._write_fake_calls([
            {"mode": "ok", "envelope": {"conversation_id": "d4", "status": "SUCCESS",
                                        "response": "# 3.1 方案 r4\n\n## 本版改动清单\n1. 改行号\n\n## 与提示不一致之处\n无\n"}},
            {"mode": "ok", "envelope": {"conversation_id": "rv4", "status": "SUCCESS", "response": "revise",
                                        "structured_output": {
                                            "verdict": "REVISE", "needs_spec_change": False, "needs_product_decision": False,
                                            "findings": [{"severity": "BLOCKING", "title": "R4_LEFT", "location": "方案", "detail": "R4_LEFT"}],
                                            "review_markdown": "# 第 4 轮\n\n## 与提示不一致之处\n无\n"}}},
        ])
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["halt_code"], "PLAN_FIX_ROUNDS_EXCEEDED")
        self.assertEqual(st["phase"], "REVIEW_PLAN")
        self.assertEqual(st["plan_fix_round"], 3)
        self.assertEqual(st["base_main_sha"], new_main)
        draft_r4_in = (step_dir / "02-draft-plan-r4.in.md").read_text(encoding="utf-8")
        self.assertIn(f"## 上一版方案（第 3 版）：`{step_dir / '02-plan-r3.md'}`", draft_r4_in)
        self.assertIn("REVIEW_R3_MARKER", draft_r4_in)
        review_r4_in = (step_dir / "03-review-plan-r4.in.md").read_text(encoding="utf-8")
        self.assertIn(f"- 上一版方案（第 `3` 版）：`{step_dir / '02-plan-r3.md'}`", review_r4_in)
        self.assertIn(f"- 上一轮审查意见（第 `3` 轮）：`{step_dir / '03-review-plan-r3.md'}`", review_r4_in)
        for name, orig in snapshots.items():
            self.assertEqual((step_dir / name).read_bytes(), orig, f"已有文件不应被覆盖: {name}")
        # 新上限也用完：再续跑被拒，state.json 逐字节不变
        orig_state = (run_dir / "state.json").read_bytes()
        err_buf = io.StringIO()
        with contextlib.redirect_stderr(err_buf):
            rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_HALT)
        self.assertIn("RESUME_PLAN_FIX_ROUNDS_STILL_EXCEEDED", err_buf.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state)

    def _assert_plan_rounds_resume_refused(self, label: str, cap: int, code: str, **kwargs) -> None:
        """上限没提高、或现场文件与计数对不上时，一律拒绝续跑：state.json、步骤工作树都不动，也不调用 agy。"""
        _, run_dir, _ = self._build_halted_plan_rounds_exceeded_run(f"20261221-131000-{label}", **kwargs)
        self._advance_main_with_framework_commit(f"advance {label}")
        orig_state = (run_dir / "state.json").read_bytes()
        self._write_fake_calls([])
        engine = PipelineEngine(self.cfg, self._make_deps())
        err_buf = io.StringIO()
        with mock.patch.object(auto_pipeline_cli, "MAX_PLAN_FIX_ROUNDS", cap), contextlib.redirect_stderr(err_buf):
            rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertIn(code, err_buf.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state)
        self.assertTrue((self.cfg.worktrees_dir / "step-3.1").exists())
        recorded = json.loads(self.fake_state_path.read_text(encoding="utf-8")).get("recorded_invocations", [])
        self.assertEqual(recorded, [])

    def test_plan_rounds_exceeded_resume_refused_when_cap_not_raised(self):
        self._assert_plan_rounds_resume_refused("cap-not-raised", 2, "RESUME_PLAN_FIX_ROUNDS_STILL_EXCEEDED")

    def test_plan_rounds_exceeded_resume_refused_when_last_verdict_not_revise(self):
        self._assert_plan_rounds_resume_refused("verdict-pass", 3, "RESUME_PLAN_FIX_ROUNDS_VERDICT_NOT_REVISE", r3_verdict="PASS")

    def test_plan_rounds_exceeded_resume_refused_when_last_review_missing(self):
        self._assert_plan_rounds_resume_refused("review-missing", 3, "RESUME_PLAN_FIX_ROUNDS_FILES_MISMATCH", drop_review_r3=True)

    def _commit_decision_on_main(self, text: str) -> str:
        (self.repo / "docs/process").mkdir(parents=True, exist_ok=True)
        (self.repo / "docs/process/decisions.md").write_text(text, encoding="utf-8")
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "docs(process): grant decision"])
        self._git(self.repo, ["push", "origin", "main"])
        return self._git_out(self.repo, ["rev-parse", "HEAD"])

    @staticmethod
    def _grant_decision_text(dec_id: str, step_id: str, run_id: str) -> str:
        return (
            "# decisions\n\n"
            f"## {dec_id}：批准多给一轮\n\n"
            f"- **结论**：步骤 `{step_id}`，运行 `{run_id}`，多给一轮。\n\n"
            "---\n\n## DEC-20261221-98：别的决定\n\n- 无关\n"
        )

    def test_grant_plan_round_resumes_by_recorded_decision_and_refuses_reuse(self):
        """上限未提高时按决定记录批准多给一轮：在最新一版上写下一版；同一决定不能再用；不带批准则提示用法。"""
        run_name = "20261221-140000-grant"
        _, run_dir, step_dir = self._build_halted_plan_rounds_exceeded_run(run_name)
        snapshots = {p.name: p.read_bytes() for p in step_dir.iterdir() if p.is_file()}
        new_main = self._commit_decision_on_main(self._grant_decision_text("DEC-20261221-99", "3.1", run_name))
        self._write_fake_calls([
            {"mode": "ok", "envelope": {"conversation_id": "d4", "status": "SUCCESS",
                                        "response": "# 3.1 方案 r4\n\n## 本版改动清单\n1. 去掉行号\n\n## 与提示不一致之处\n无\n"}},
            {"mode": "ok", "envelope": {"conversation_id": "rv4", "status": "SUCCESS", "response": "revise",
                                        "structured_output": {
                                            "verdict": "REVISE", "needs_spec_change": False, "needs_product_decision": False,
                                            "findings": [{"severity": "BLOCKING", "title": "LEFT", "location": "方案", "detail": "LEFT"}],
                                            "review_markdown": "# 第 4 轮\n\n## 与提示不一致之处\n无\n"}}},
        ])
        engine = PipelineEngine(self.cfg, self._make_deps())
        with mock.patch.object(auto_pipeline_cli, "MAX_PLAN_FIX_ROUNDS", 2):
            rc = engine.resume("latest", grant_dec="DEC-20261221-99")
        self.assertEqual(rc, EXIT_CODE_HALT)
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["halt_code"], "PLAN_FIX_ROUNDS_EXCEEDED")
        self.assertEqual(st["plan_fix_round"], 3)
        self.assertEqual(st["base_main_sha"], new_main)
        self.assertIn("方案已修订 3 轮仍未通过审查（上限 2 轮）", st["halt_reason"])
        grants = (step_dir / "plan-round-grants.jsonl").read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(grants), 1)
        g = json.loads(grants[0])
        self.assertEqual(set(g), {"dec_id", "step_id", "plan_fix_round_before", "main_sha", "granted_at"})
        self.assertEqual((g["dec_id"], g["step_id"], g["plan_fix_round_before"], g["main_sha"]), ("DEC-20261221-99", "3.1", 2, new_main))
        log_text = (run_dir / "pipeline.log").read_text(encoding="utf-8")
        self.assertIn("按决定 DEC-20261221-99 批准多给一轮：续跑进入第 3 轮修订（上限 2 轮）", log_text)
        self.assertIn(f"## 上一版方案（第 3 版）：`{step_dir / '02-plan-r3.md'}`", (step_dir / "02-draft-plan-r4.in.md").read_text(encoding="utf-8"))
        for name, orig in snapshots.items():
            self.assertEqual((step_dir / name).read_bytes(), orig, f"已有文件不应被覆盖: {name}")

        calls_before = len(json.loads(self.fake_state_path.read_text(encoding="utf-8")).get("recorded_invocations", []))
        orig_state = (run_dir / "state.json").read_bytes()
        for grant, code in (("DEC-20261221-99", "GRANT_PLAN_ROUND_DEC_ALREADY_USED"), (None, "--grant-plan-round <决定编号>")):
            err_buf = io.StringIO()
            with mock.patch.object(auto_pipeline_cli, "MAX_PLAN_FIX_ROUNDS", 2), contextlib.redirect_stderr(err_buf):
                rc2 = engine.resume("latest", grant_dec=grant)
            self.assertEqual(rc2, EXIT_CODE_HALT)
            self.assertIn(code, err_buf.getvalue())
            self.assertEqual((run_dir / "state.json").read_bytes(), orig_state)
            self.assertEqual(len((step_dir / "plan-round-grants.jsonl").read_text(encoding="utf-8").splitlines()), 1)
        calls_after = len(json.loads(self.fake_state_path.read_text(encoding="utf-8")).get("recorded_invocations", []))
        self.assertEqual(calls_after, calls_before)

    def _assert_grant_refused(self, label: str, cap: int, code: str, *, decision: Optional[str], halt_override: Optional[dict] = None) -> None:
        run_name = f"20261221-141000-{label}"
        _, run_dir, step_dir = self._build_halted_plan_rounds_exceeded_run(run_name)
        if halt_override:
            st = load_validated_state(run_dir / "state.json")
            st.update(halt_override)
            save_validated_state(run_dir / "state.json", st)
        if decision is not None:
            self._commit_decision_on_main(decision.replace("<RUN>", run_name))
        else:
            self._advance_main_with_framework_commit(f"advance {label}")
        orig_state = (run_dir / "state.json").read_bytes()
        self._write_fake_calls([])
        engine = PipelineEngine(self.cfg, self._make_deps())
        err_buf = io.StringIO()
        with mock.patch.object(auto_pipeline_cli, "MAX_PLAN_FIX_ROUNDS", cap), contextlib.redirect_stderr(err_buf):
            rc = engine.resume("latest", grant_dec="DEC-20261221-99")
        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertIn(code, err_buf.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state)
        self.assertFalse((step_dir / "plan-round-grants.jsonl").exists())
        self.assertTrue((self.cfg.worktrees_dir / "step-3.1").exists())
        self.assertEqual(json.loads(self.fake_state_path.read_text(encoding="utf-8")).get("recorded_invocations", []), [])

    def test_grant_plan_round_refused_when_decision_misses_run_id(self):
        self._assert_grant_refused("no-run", 2, "GRANT_PLAN_ROUND_DECISION_MISMATCH",
                                   decision=self._grant_decision_text("DEC-20261221-99", "3.1", "20261221-000000-other"))

    def test_grant_plan_round_refused_when_decision_not_on_main(self):
        self._assert_grant_refused("no-dec", 2, "GRANT_PLAN_ROUND_DECISION_NOT_FOUND", decision=None)

    def test_grant_plan_round_refused_when_cap_already_raised(self):
        self._assert_grant_refused("unneeded", 3, "GRANT_PLAN_ROUND_UNNEEDED",
                                   decision=self._grant_decision_text("DEC-20261221-99", "3.1", "<RUN>"))

    def test_grant_plan_round_refused_for_other_halts(self):
        self._assert_grant_refused("other-halt", 2, "GRANT_PLAN_ROUND_NOT_APPLICABLE",
                                   decision=self._grant_decision_text("DEC-20261221-99", "3.1", "<RUN>"),
                                   halt_override={"halt_category": 5, "halt_code": "AGY_CALL_FAILED_AFTER_RETRY"})

    def test_grant_plan_round_cli_requires_resume_and_well_formed_id(self):
        for argv, code in (
            (["--run", "--grant-plan-round", "DEC-20261221-99"], "GRANT_WITHOUT_RESUME"),
            (["--resume", "latest", "--grant-plan-round", "DEC-2026122-1"], "GRANT_PLAN_ROUND_BAD_ID"),
        ):
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc = auto_pipeline_cli.main(argv + ["--repo-root", str(self.repo), "--runs-root", str(self.runs_root)])
            self.assertEqual(rc, EXIT_CODE_HALT)
            self.assertIn(code, err_buf.getvalue())

    def test_abandon_halted_run_records_residuals_preserves_artifacts_and_allows_new_run(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/AbandonTarget.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/AbandonTarget.java").write_text("class AbandonTarget {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat(link): half step (step 3.1)"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        step_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])
        suite_wt = prepare_detached_worktree(self.repo, "suite-3.1", step_sha)

        run_dir = self.runs_root / "20261216-200000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        state = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "VERIFY_IMPL",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 1,
            "req_code": "REQ-TEST-311",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": step_sha,
            "suite_sha": step_sha,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 2,
            "halt_code": "ESCALATE_TO_USER",
            "halt_reason": "实现阶段发现需产品裁决",
            "updated_at": "2026-12-16T20:00:00",
        }
        save_validated_state(run_dir / "state.json", state)

        # 执行 --abandon latest --reason "..."
        rc_ab = auto_pipeline_cli.main([
            "--abandon",
            "latest",
            "--reason",
            "记录决定后放弃旧运行重开",
            "--repo-root",
            str(self.repo),
            "--runs-root",
            str(self.runs_root),
        ])
        self.assertEqual(rc_ab, EXIT_CODE_OK)

        # 核对状态改为 ABANDONED（无新增键），--status 能正常显示 ABANDONED
        st_after = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_after["status"], "ABANDONED")
        out_status = io.StringIO()
        with contextlib.redirect_stdout(out_status):
            rc_st = auto_pipeline_cli.main([
                "--status",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc_st, EXIT_CODE_OK)
        parsed_status = json.loads(out_status.getvalue())
        self.assertEqual(parsed_status["state"]["status"], "ABANDONED")

        # 核对 pipeline.log 与 ABANDONED.md 记录了原因、阶段、代码与现场残留清单
        log_txt = (run_dir / "pipeline.log").read_text(encoding="utf-8")
        self.assertIn("记录决定后放弃旧运行重开", log_txt)
        ab_md = (run_dir / "ABANDONED.md").read_text(encoding="utf-8")
        self.assertIn("记录决定后放弃旧运行重开", ab_md)
        self.assertIn("VERIFY_IMPL", ab_md)
        self.assertIn("ESCALATE_TO_USER", ab_md)
        self.assertIn(f"step-3.1 ({step_sha})", ab_md)
        self.assertIn(f"origin/step-3.1 ({step_sha})", ab_md)
        self.assertIn(str(step_wt), ab_md)
        self.assertIn(str(suite_wt), ab_md)
        self.assertIn("REQ-TEST-311", ab_md)

        # 核对未删除任何分支、工作树或文件，也未改需求单
        self.assertTrue(step_wt.exists())
        self.assertTrue(suite_wt.exists())
        self.assertNotEqual(self._git_out(self.repo, ["ls-remote", "--heads", "origin", "step-3.1"]), "")
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "refs/heads/step-3.1"]), step_sha)
        self.assertEqual(len(self.ticket_calls), 0)

        # 对已放弃运行调用 --resume 必须拒绝且状态仍保持 ABANDONED
        err_res = io.StringIO()
        with contextlib.redirect_stderr(err_res):
            rc_res_ab = auto_pipeline_cli.main([
                "--resume",
                "latest",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc_res_ab, EXIT_CODE_HALT)
        self.assertEqual(load_validated_state(run_dir / "state.json")["status"], "ABANDONED")

        # 放弃后“未结束运行”扫描将其视为已结束，允许新开 --run（将前置门禁置 OPEN 验证新运行正常创建并停在门禁，而非报 UNFINISHED_RUN_EXISTS）
        self._write_queue(gate_status="OPEN")
        self._git(self.repo, ["commit", "-am", "reopen gate for new run test"])
        self._git(self.repo, ["push", "origin", "main"])
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc_new = engine.start_new(mode="run")
        self.assertEqual(rc_new, EXIT_CODE_GATE)
        new_run_dir = (self.runs_root / "latest").resolve()
        self.assertNotEqual(new_run_dir, run_dir)
        self.assertEqual(load_validated_state(new_run_dir / "state.json")["halt_code"], "QUEUE_GATE_OPEN")

    def test_abandon_refused_when_already_merged(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        (self.repo / "server/src/main/java/AlreadyMerged.java").parent.mkdir(parents=True, exist_ok=True)
        (self.repo / "server/src/main/java/AlreadyMerged.java").write_text("class AlreadyMerged {}\n", encoding="utf-8")
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "feat: already merged on main (step 3.1)"])
        self._git(self.repo, ["push", "origin", "main"])
        merged_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        run_dir = self.runs_root / "20261216-201500"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")

        def _make_state(phase_val: str, ver_sha):
            return {
                "schema_version": 1,
                "run_id": run_dir.name,
                "mode": "step",
                "status": "HALTED_FOR_USER",
                "step_id": "3.1",
                "phase": phase_val,
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 1,
                "subgoal_total": 1,
                "req_code": "REQ-TEST-312",
                "base_main_sha": base_sha,
                "prev_branch_anchor_sha": merged_sha,
                "suite_sha": merged_sha,
                "verified_sha": ver_sha,
                "pre_restart_pid": 11111,
                "declared_db_delta": None,
                "completed_steps": [],
                "halt_category": 4,
                "halt_code": "RESTART_FAILED",
                "halt_reason": "restart failed",
                "updated_at": "2026-12-16T20:15:00",
            }

        # 情形 1 & 2：MERGE_STAGE_2 与 MERGE_STAGE_3 -> ABANDON_REFUSED_ALREADY_MERGED，退出码 20
        for ph in ("MERGE_STAGE_2", "MERGE_STAGE_3"):
            save_validated_state(run_dir / "state.json", _make_state(ph, None))
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc = auto_pipeline_cli.main([
                    "--abandon",
                    "latest",
                    "--reason",
                    "企图放弃已合入运行",
                    "--repo-root",
                    str(self.repo),
                    "--runs-root",
                    str(self.runs_root),
                ])
            self.assertEqual(rc, EXIT_CODE_HALT)
            self.assertIn("ABANDON_REFUSED_ALREADY_MERGED", err_buf.getvalue())
            self.assertEqual(load_validated_state(run_dir / "state.json")["status"], "HALTED_FOR_USER")
            self.assertFalse((run_dir / "ABANDONED.md").exists())

        # 情形 3：阶段仍记录为 MERGE_STAGE_1，但 verified_sha 不为空且已是 origin/main 祖先 -> 同样拒绝放弃
        save_validated_state(run_dir / "state.json", _make_state("MERGE_STAGE_1", merged_sha))
        err_buf3 = io.StringIO()
        with contextlib.redirect_stderr(err_buf3):
            rc3 = auto_pipeline_cli.main([
                "--abandon",
                str(run_dir),
                "--reason",
                "企图放弃已推上 main 的运行",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc3, EXIT_CODE_HALT)
        self.assertIn("ABANDON_REFUSED_ALREADY_MERGED", err_buf3.getvalue())
        self.assertEqual(load_validated_state(run_dir / "state.json")["status"], "HALTED_FOR_USER")
        self.assertFalse((run_dir / "ABANDONED.md").exists())

    def test_abandon_rejects_non_halted_runs_active_lock_and_missing_reason(self):
        base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        run_dir = self.runs_root / "20261216-203000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")

        for non_halted_status in ("RUNNING", "COMPLETED", "DRY_RUN_DONE", "ABANDONED"):
            st = {
                "schema_version": 1,
                "run_id": run_dir.name,
                "mode": "dry-run-step" if non_halted_status == "DRY_RUN_DONE" else "step",
                "status": non_halted_status,
                "step_id": "3.1",
                "phase": "DRY_RUN_DONE" if non_halted_status == "DRY_RUN_DONE" else "COMPLETED",
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 0,
                "subgoal_total": 0,
                "req_code": None,
                "base_main_sha": base_sha,
                "prev_branch_anchor_sha": base_sha,
                "suite_sha": None,
                "verified_sha": None,
                "pre_restart_pid": None,
                "declared_db_delta": None,
                "completed_steps": [],
                "halt_category": None,
                "halt_code": None,
                "halt_reason": None,
                "updated_at": "2026-12-16T20:30:00",
            }
            save_validated_state(run_dir / "state.json", st)
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc = auto_pipeline_cli.main([
                    "--abandon",
                    "latest",
                    "--reason",
                    "尝试放弃非 HALTED_FOR_USER 运行",
                    "--repo-root",
                    str(self.repo),
                    "--runs-root",
                    str(self.runs_root),
                ])
            self.assertEqual(rc, EXIT_CODE_HALT)
            self.assertIn("ABANDON_STATUS_NOT_HALTED", err_buf.getvalue())
            self.assertEqual(load_validated_state(run_dir / "state.json")["status"], non_halted_status)

        # 缺少 --reason 或为空白时拒绝
        err_no_reason = io.StringIO()
        with contextlib.redirect_stderr(err_no_reason):
            rc_nr = auto_pipeline_cli.main([
                "--abandon",
                "latest",
                "--reason",
                "   ",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc_nr, EXIT_CODE_HALT)
        self.assertIn("ABANDON_REASON_REQUIRED", err_no_reason.getvalue())

        # 单实例锁被其他活跃进程（用父进程 PID 模拟不同于当前进程的存活 PID）持有时拒绝
        st["status"] = "HALTED_FOR_USER"
        st["phase"] = "REVIEW_PLAN"
        st["mode"] = "step"
        save_validated_state(run_dir / "state.json", st)
        other_alive_pid = os.getppid() if os.getppid() > 1 else 1
        if other_alive_pid != os.getpid():
            (self.runs_root / ".pipeline.lock").write_text(
                json.dumps({"pid": other_alive_pid, "run_id": "other-live", "started_at": "2026-12-16T20:31:00"}),
                encoding="utf-8",
            )
            try:
                err_lk = io.StringIO()
                with contextlib.redirect_stderr(err_lk):
                    rc_lk = auto_pipeline_cli.main([
                        "--abandon",
                        "latest",
                        "--reason",
                        "锁被占用",
                        "--repo-root",
                        str(self.repo),
                        "--runs-root",
                        str(self.runs_root),
                    ])
                self.assertEqual(rc_lk, EXIT_CODE_HALT)
                self.assertIn("PIPELINE_ALREADY_RUNNING", err_lk.getvalue())
            finally:
                (self.runs_root / ".pipeline.lock").unlink(missing_ok=True)

    def test_preflight_halts_when_remote_step_branch_exists(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        # 在远端构造残留的 step-3.1 分支，同时删除本地工作树与本地分支（证明仅远端残留也会被 PREFLIGHT 拦截且不自动清理）
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        self._git(step_wt, ["commit", "--allow-empty", "-m", "leftover remote step 3.1"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        leftover_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])
        remove_worktree_if_exists(self.repo, step_wt, force=True)
        self._git(self.repo, ["branch", "-D", branch])

        self.ticket_calls.clear()
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.start_new(mode="step", target_step_id="3.1")
        self.assertEqual(rc, EXIT_CODE_HALT)
        run_dir = (self.runs_root / "latest").resolve()
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["status"], "HALTED_FOR_USER")
        self.assertEqual(st["phase"], "PREFLIGHT")
        self.assertEqual(st["halt_category"], 7)
        self.assertEqual(st["halt_code"], "STEP_REMOTE_BRANCH_EXISTS")
        self.assertEqual(len(self.ticket_calls), 0, "PREFLIGHT 因远端分支残留停下时不应新建需求单")
        # 确认远端残留分支未被自动清理
        rem_out = self._git_out(self.repo, ["ls-remote", "--heads", "origin", "step-3.1"])
        self.assertIn(leftover_sha, rem_out)

    def test_poc_a_rejected_unpushed_resume_preserves_state_and_allows_resume_after_push(self):
        self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)
        step_dir = run_dir / "steps" / "3.1"
        orig_state_bytes = (run_dir / "state.json").read_bytes()
        orig_halted_bytes = (run_dir / "HALTED.md").read_bytes()

        # 用户本地提交了决定但忘记 git push -> 续跑被 RESUME_MAIN_NOT_SYNCED 拒绝，state.json 与 HALTED.md 逐字节不变
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-POC-A\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): answer locally without push"])
        err_buf = io.StringIO()
        with contextlib.redirect_stderr(err_buf):
            rc1 = engine.resume("latest")
        self.assertEqual(rc1, EXIT_CODE_HALT)
        self.assertIn("RESUME_MAIN_NOT_SYNCED", err_buf.getvalue())
        self.assertIn("RESUME_MAIN_NOT_SYNCED", (run_dir / "pipeline.log").read_text(encoding="utf-8"))
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)
        self.assertEqual((run_dir / "HALTED.md").read_bytes(), orig_halted_bytes)

        # 补推到 origin/main 后再续跑 -> 正常回到 DRAFT_PLAN 并写出 r2
        self._git(self.repo, ["push", "origin", "main"])
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "poca-d2",
                    "status": "SUCCESS",
                    "response": "# 3.1 第 2 轮方案\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "poca-rv2",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 第 2 轮审查通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "poca-gi1",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [
                            {"id": "sg1", "title": "实现 3.1", "prompt_markdown": "实现 3.1 并提交推送。"}
                        ],
                    },
                },
            },
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/PocA.java": "class PocA {}\n"},
                    "commits": ["feat(link): 实现 3.1 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {
                    "conversation_id": "poca-im1",
                    "status": "SUCCESS",
                    "response": "完成提交。\n\n## 与方案不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "poca-vi1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_OK)
        self.assertTrue((step_dir / "02-plan-r2.md").is_file())
        self.assertTrue((step_dir / "03-review-plan-r2.md").is_file())
        self.assertEqual(load_validated_state(run_dir / "state.json")["status"], "COMPLETED")

    def test_poc_b_post_impl_escalation_rejects_before_dirty_main_and_preserves_state(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/PocB.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/PocB.java").write_text("class PocB {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: poc b (step 3.1)"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        step_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])

        run_dir = self.runs_root / "20261216-210000"
        step_dir = run_dir / "steps" / "3.1"
        step_dir.mkdir(parents=True)
        (step_dir / "02-plan-r1.md").write_text("# plan r1\n", encoding="utf-8")
        (step_dir / "03-review-plan-r1.md").write_text("# review r1\n", encoding="utf-8")
        (step_dir / "05b-suite-r0.json").write_text("{}\n", encoding="utf-8")
        os.symlink(run_dir.name, self.runs_root / "latest")
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "VERIFY_IMPL",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 1,
            "req_code": "REQ-POC-B",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": step_sha,
            "suite_sha": step_sha,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 2,
            "halt_code": "ESCALATE_TO_USER",
            "halt_reason": "post impl escalation",
            "updated_at": "2026-12-16T21:00:00",
        }
        save_validated_state(run_dir / "state.json", st)
        (run_dir / "HALTED.md").write_text("# original halted md\n", encoding="utf-8")
        orig_state_bytes = (run_dir / "state.json").read_bytes()
        orig_halted_bytes = (run_dir / "HALTED.md").read_bytes()

        # 主工作区有未跟踪文件时续跑 -> 先命中 RESUME_ESCALATION_POST_IMPL，且 state.json 与 HALTED.md 不变
        dirty_file = self.repo / "UNTRACKED_TEMP.txt"
        dirty_file.write_text("oops\n", encoding="utf-8")
        engine = PipelineEngine(self.cfg, self._make_deps())
        err1 = io.StringIO()
        with contextlib.redirect_stderr(err1):
            rc1 = engine.resume("latest")
        self.assertEqual(rc1, EXIT_CODE_HALT)
        self.assertIn("RESUME_ESCALATION_POST_IMPL", err1.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)
        self.assertEqual((run_dir / "HALTED.md").read_bytes(), orig_halted_bytes)

        # 清掉脏文件后再续跑（即便预置了 PASS 假响应）-> 仍被 RESUME_ESCALATION_POST_IMPL 拒绝，绝不进入 VERIFY_IMPL 或合入
        dirty_file.unlink()
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "bypass-vi",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# bypassed\n\n## 与提示不一致之处\n无\n",
                    },
                },
            }
        ])
        err2 = io.StringIO()
        with contextlib.redirect_stderr(err2):
            rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_HALT)
        self.assertIn("RESUME_ESCALATION_POST_IMPL", err2.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)
        self.assertEqual((run_dir / "HALTED.md").read_bytes(), orig_halted_bytes)
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "origin/main"]), base_sha)

    def test_rejected_resume_for_category_4_preserves_state_json_and_halted_md_and_notifies(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/Cat4.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/Cat4.java").write_text("class Cat4 {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: cat4 (step 3.1)"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        step_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])

        run_dir = self.runs_root / "20261216-210500"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "IMPLEMENT",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 2,
            "req_code": "REQ-CAT-4",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": step_sha,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 4,
            "halt_code": "STEP_COMMIT_COUNT_INVALID",
            "halt_reason": "original category 4 halt reason",
            "updated_at": "2026-12-16T21:05:00",
        }
        save_validated_state(run_dir / "state.json", st)
        (run_dir / "HALTED.md").write_text("# Original Category 4 Halted Record\n", encoding="utf-8")
        orig_state_bytes = (run_dir / "state.json").read_bytes()
        orig_halted_bytes = (run_dir / "HALTED.md").read_bytes()

        (step_wt / "dirty_cat4.txt").write_text("dirty\n", encoding="utf-8")
        notified = []
        orig_notify = auto_pipeline_cli.send_macos_notification
        auto_pipeline_cli.send_macos_notification = lambda msg, **kw: (notified.append((msg, kw)) or True)
        try:
            engine = PipelineEngine(self.cfg, self._make_deps())
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc = engine.resume("latest")
        finally:
            auto_pipeline_cli.send_macos_notification = orig_notify

        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_state_bytes)
        self.assertEqual((run_dir / "HALTED.md").read_bytes(), orig_halted_bytes)
        self.assertIn("RESUME_STEP_WORKTREE_DIRTY", err_buf.getvalue())
        log_txt = (run_dir / "pipeline.log").read_text(encoding="utf-8")
        self.assertIn("cat=7", log_txt)
        self.assertIn("RESUME_STEP_WORKTREE_DIRTY", log_txt)
        self.assertEqual(len(notified), 1)

    def test_poc_c_pre_impl_resume_deletes_orphan_local_step_branch_and_syncs_review_ro(self):
        s1 = self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)
        step_wt = self.repo / ".worktrees" / "step-3.1"
        review_wt = self.repo / ".worktrees" / "review-ro"
        remove_worktree_if_exists(self.repo, step_wt, force=True)
        self.assertFalse(step_wt.exists())
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "refs/heads/step-3.1"]), s1)
        self.assertEqual(self._git_out(review_wt, ["rev-parse", "HEAD"]), s1)

        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-POC-C\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): answer poc c"])
        self._git(self.repo, ["push", "origin", "main"])
        s2 = self._git_out(self.repo, ["rev-parse", "HEAD"])
        self.assertNotEqual(s1, s2)

        # 用 fake_agy 在 DRAFT_PLAN(r2) 后停在 REVIEW_PLAN(r2) 上报，直接核对 step-3.1 与 review-ro 均已在新基线 s2 上
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "pocc-d2",
                    "status": "SUCCESS",
                    "response": "# r2\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "pocc-rv2",
                    "status": "SUCCESS",
                    "response": "esc",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": False,
                        "needs_product_decision": True,
                        "findings": [],
                        "review_markdown": "# stop\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertEqual(self._git_out(step_wt, ["rev-parse", "HEAD"]), s2)
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "refs/heads/step-3.1"]), s2)
        self.assertEqual(self._git_out(review_wt, ["rev-parse", "HEAD"]), s2)
        self.assertTrue((step_wt / "docs/process/decisions.md").read_text(encoding="utf-8").endswith("## DEC-POC-C\n"))

    def test_pre_impl_resume_halts_when_origin_main_rewound_or_rewritten(self):
        s1 = self._prepare_resolved_gate_for_3_1()
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-S2\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "advance to s2"])
        self._git(self.repo, ["push", "origin", "main"])
        s2 = self._git_out(self.repo, ["rev-parse", "HEAD"])

        run_dir = self.runs_root / "20261216-212000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "DRAFT_PLAN",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 0,
            "subgoal_total": 0,
            "req_code": "REQ-REWIND",
            "base_main_sha": s2,
            "prev_branch_anchor_sha": s2,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 5,
            "halt_code": "AGY_CALL_FAILED_AFTER_RETRY",
            "halt_reason": "timeout",
            "updated_at": "2026-12-16T21:20:00",
        }
        save_validated_state(run_dir / "state.json", st)

        # 将本地与远端 main 回退回 s1（merge-base --is-ancestor s2 s1 退出码为 1）-> 第 7 类判停
        self._git(self.repo, ["reset", "--hard", s1])
        self._git(self.repo, ["push", "--force", "origin", "main"])
        orig_bytes = (run_dir / "state.json").read_bytes()
        engine = PipelineEngine(self.cfg, self._make_deps())
        err1 = io.StringIO()
        with contextlib.redirect_stderr(err1):
            rc1 = engine.resume("latest")
        self.assertEqual(rc1, EXIT_CODE_HALT)
        self.assertIn("RESUME_MAIN_NOT_FAST_FORWARD", err1.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

        # base_main_sha 为不存在的提交（merge-base --is-ancestor 退出码非 0/1，为 128）-> 区分错误码判停
        st["base_main_sha"] = "deadbeef" * 5
        st["prev_branch_anchor_sha"] = "deadbeef" * 5
        save_validated_state(run_dir / "state.json", st)
        err2 = io.StringIO()
        with contextlib.redirect_stderr(err2):
            rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_HALT)
        self.assertIn("RESUME_MAIN_ANCESTOR_CHECK_FAILED", err2.getvalue())

    def test_pre_impl_resume_halts_when_local_step_branch_points_elsewhere(self):
        s1 = self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)
        step_wt = self.repo / ".worktrees" / "step-3.1"
        # 在 step-3.1 上做一个额外本地提交后再移除工作树，使本地 refs/heads/step-3.1 != base_sha (s1)
        self._git(step_wt, ["commit", "--allow-empty", "-m", "stray local commit on step-3.1"])
        other_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])
        remove_worktree_if_exists(self.repo, step_wt, force=True)

        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-OTHER\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): advance main"])
        self._git(self.repo, ["push", "origin", "main"])

        orig_bytes = (run_dir / "state.json").read_bytes()
        err_buf = io.StringIO()
        with contextlib.redirect_stderr(err_buf):
            rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertIn("RESUME_PRE_IMPL_BRANCH_MISMATCH", err_buf.getvalue())
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "refs/heads/step-3.1"]), other_sha)
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

    def test_prepare_step_worktree_allow_existing_clean_enforces_expected_head_sha(self):
        s1 = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", s1)
        self._git(step_wt, ["commit", "--allow-empty", "-m", "step commit 1 (step 3.1)"])
        step_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])

        # 1. 工作树仍在，allow_existing_clean=True 但未传 expected_head_sha（期望等于 s1）-> 判停
        with self.assertRaises(PipelineHaltError) as ctx_wt:
            prepare_step_worktree(self.repo, "3.1", s1, allow_existing_clean=True)
        self.assertEqual(ctx_wt.exception.category, 7)

        # 2. 显式传入 expected_head_sha=step_sha -> 允许复用
        wt_ok, br_ok = prepare_step_worktree(
            self.repo,
            "3.1",
            s1,
            allow_existing_clean=True,
            expected_head_sha=step_sha,
        )
        self.assertEqual(wt_ok, step_wt)
        self.assertEqual(br_ok, branch)

        # 3. 工作树已移除，但本地分支仍在 step_sha != s1，未传 expected_head_sha -> 判停
        remove_worktree_if_exists(self.repo, step_wt, force=True)
        with self.assertRaises(PipelineHaltError) as ctx_br:
            prepare_step_worktree(self.repo, "3.1", s1, allow_existing_clean=True)
        self.assertEqual(ctx_br.exception.category, 7)

        # 4. 工作树已移除，显式传入 expected_head_sha=step_sha -> 正常挂回 step_sha
        wt_re, _ = prepare_step_worktree(
            self.repo,
            "3.1",
            s1,
            allow_existing_clean=True,
            expected_head_sha=step_sha,
        )
        self.assertEqual(self._git_out(wt_re, ["rev-parse", "HEAD"]), step_sha)

    def test_poc_d1_abandon_halts_when_merge_base_exits_non_0_1(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        run_dir = self.runs_root / "20261216-213000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "MERGE_STAGE_1",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 1,
            "req_code": "REQ-POC-D1",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": base_sha,
            "suite_sha": base_sha,
            "verified_sha": "deadbeef" * 5,  # 不存在的提交 -> git merge-base 退出码 128
            "pre_restart_pid": 12345,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 4,
            "halt_code": "MERGE_ERROR",
            "halt_reason": "test",
            "updated_at": "2026-12-16T21:30:00",
        }
        save_validated_state(run_dir / "state.json", st)
        orig_bytes = (run_dir / "state.json").read_bytes()

        err_buf = io.StringIO()
        with contextlib.redirect_stderr(err_buf):
            rc = auto_pipeline_cli.main([
                "--abandon",
                "latest",
                "--reason",
                "poc d1 invalid verified_sha",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertIn("ABANDON_ANCESTOR_CHECK_FAILED", err_buf.getvalue())
        self.assertFalse((run_dir / "ABANDONED.md").exists())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

    def test_poc_d2_abandon_halts_on_ls_remote_or_show_ref_failure_without_writing_abandoned_md(self):
        from unittest import mock

        base_sha = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        self._git(step_wt, ["commit", "--allow-empty", "-m", "step 3.1"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        step_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])

        run_dir = self.runs_root / "20261216-213500"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "VERIFY_IMPL",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 1,
            "req_code": "REQ-POC-D2",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": step_sha,
            "suite_sha": step_sha,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 2,
            "halt_code": "ESCALATE_TO_USER",
            "halt_reason": "test",
            "updated_at": "2026-12-16T21:35:00",
        }
        save_validated_state(run_dir / "state.json", st)
        orig_bytes = (run_dir / "state.json").read_bytes()
        engine = PipelineEngine(self.cfg, self._make_deps())

        # 1. PoC D2：git ls-remote 失败时必须抛第 5 类错误，不写出 ABANDONED.md，state.json 不变
        orig_run = subprocess.run

        def _fail_ls_remote(cmd, *args, **kwargs):
            if isinstance(cmd, list) and "ls-remote" in cmd:
                return subprocess.CompletedProcess(cmd, 128, stdout="", stderr="fatal: network down\n")
            return orig_run(cmd, *args, **kwargs)

        with mock.patch.object(subprocess, "run", side_effect=_fail_ls_remote):
            with self.assertRaises(PipelineHaltError) as ctx_ls:
                engine.abandon("latest", "poc d2 ls-remote fail")
        self.assertEqual(ctx_ls.exception.category, 5)
        self.assertEqual(ctx_ls.exception.code, "GIT_LS_REMOTE_FAILED")
        self.assertFalse((run_dir / "ABANDONED.md").exists())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

        # 2. 本地 show-ref --verify 返回非 0/1（如 128）时必须抛第 7 类错误，不写出 ABANDONED.md，state.json 不变
        def _fail_show_ref(cmd, *args, **kwargs):
            if isinstance(cmd, list) and "show-ref" in cmd:
                return subprocess.CompletedProcess(cmd, 128, stdout="", stderr="fatal: bad ref\n")
            return orig_run(cmd, *args, **kwargs)

        with mock.patch.object(subprocess, "run", side_effect=_fail_show_ref):
            with self.assertRaises(PipelineHaltError) as ctx_sr:
                engine.abandon("latest", "show-ref unexpected exit code")
        self.assertEqual(ctx_sr.exception.category, 7)
        self.assertFalse((run_dir / "ABANDONED.md").exists())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

    def test_abandon_refused_when_local_main_contains_verified_sha_but_remote_does_not(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", base_sha)
        (step_wt / "server/src/main/java/LocalMerged.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/LocalMerged.java").write_text("class LocalMerged {}\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "feat: local ff merged not pushed (step 3.1)"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        step_sha = self._git_out(step_wt, ["rev-parse", "HEAD"])

        # 模拟 MERGE_STAGE_1 中本地 main 已快进合入 step_sha，但推送到 origin/main 失败
        self._git(self.repo, ["merge", "--ff-only", branch])
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "refs/heads/main"]), step_sha)
        self.assertEqual(self._git_out(self.repo, ["rev-parse", "refs/remotes/origin/main"]), base_sha)

        run_dir = self.runs_root / "20261216-214000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "MERGE_STAGE_1",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 1,
            "req_code": "REQ-LOCAL-MERGED",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": step_sha,
            "suite_sha": step_sha,
            "verified_sha": step_sha,
            "pre_restart_pid": 11111,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 5,
            "halt_code": "PUSH_MAIN_FAILED",
            "halt_reason": "push failed after local ff merge",
            "updated_at": "2026-12-16T21:40:00",
        }
        save_validated_state(run_dir / "state.json", st)
        orig_bytes = (run_dir / "state.json").read_bytes()

        err_buf = io.StringIO()
        with contextlib.redirect_stderr(err_buf):
            rc = auto_pipeline_cli.main([
                "--abandon",
                "latest",
                "--reason",
                "attempt abandon after local merge",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc, EXIT_CODE_HALT)
        self.assertIn("ABANDON_REFUSED_ALREADY_MERGED", err_buf.getvalue())
        self.assertFalse((run_dir / "ABANDONED.md").exists())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

        # 对称情形：origin/main 已包含 step_sha，即便本地 main 停在旧基线 base_sha，也同样拒绝放弃
        self._git(self.repo, ["push", "origin", "main"])
        self._git(self.repo, ["reset", "--hard", base_sha])
        err_buf2 = io.StringIO()
        with contextlib.redirect_stderr(err_buf2):
            rc2 = auto_pipeline_cli.main([
                "--abandon",
                "latest",
                "--reason",
                "attempt abandon when remote main already merged",
                "--repo-root",
                str(self.repo),
                "--runs-root",
                str(self.runs_root),
            ])
        self.assertEqual(rc2, EXIT_CODE_HALT)
        self.assertIn("ABANDON_REFUSED_ALREADY_MERGED", err_buf2.getvalue())
        self.assertFalse((run_dir / "ABANDONED.md").exists())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

    def test_escalation_in_gen_plan_prompt_resumes_in_gen_plan_prompt_and_halts_if_prompt_exists(self):
        self._prepare_resolved_gate_for_3_1()
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gpp-esc1",
                    "status": "SUCCESS",
                    "response": "escalate in gen_plan_prompt",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": True,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "",
                        "escalation_reason": "GPP_ESC_MARKER: 规范五、2 缺少边界定义",
                    },
                },
            }
        ])
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc1 = engine.start_new(mode="step", target_step_id="3.1")
        self.assertEqual(rc1, EXIT_CODE_HALT)
        run_dir = (self.runs_root / "latest").resolve()
        step_dir = run_dir / "steps" / "3.1"
        st1 = load_validated_state(run_dir / "state.json")
        self.assertEqual(st1["phase"], "GEN_PLAN_PROMPT")
        self.assertEqual(st1["halt_category"], 1)
        self.assertFalse((step_dir / "01-plan-prompt.md").exists())

        # 答复合入 main
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-GPP\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): answer gen_plan_prompt escalation"])
        self._git(self.repo, ["push", "origin", "main"])
        new_main_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        # 反例：若此时 01-plan-prompt.md 已存在 -> 拒绝续跑（第 7 类 PLAN_PROMPT_ALREADY_EXISTS），state.json 不变
        orig_st_bytes = (run_dir / "state.json").read_bytes()
        (step_dir / "01-plan-prompt.md").write_text("stray prompt\n", encoding="utf-8")
        err_conflict = io.StringIO()
        with contextlib.redirect_stderr(err_conflict):
            rc_conflict = engine.resume("latest")
        self.assertEqual(rc_conflict, EXIT_CODE_HALT)
        self.assertIn("PLAN_PROMPT_ALREADY_EXISTS", err_conflict.getvalue())
        self.assertEqual((run_dir / "state.json").read_bytes(), orig_st_bytes)
        (step_dir / "01-plan-prompt.md").unlink()

        # 正例：留在 GEN_PLAN_PROMPT，在新基线上重新生成 01-plan-prompt.md（调用产物写入 -resume1），随后写出 r1 并完成
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gpp-ready2",
                    "status": "SUCCESS",
                    "response": "ready",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "NEW_BASELINE_PLAN_PROMPT_MARKER: 请按新决定出方案。",
                        "escalation_reason": "",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gpp-d1",
                    "status": "SUCCESS",
                    "response": "# 3.1 方案 r1\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gpp-rv1",
                    "status": "SUCCESS",
                    "response": "esc to inspect",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": False,
                        "needs_product_decision": True,
                        "findings": [],
                        "review_markdown": "# 停在 REVIEW_PLAN 供检查\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_HALT)
        st2 = load_validated_state(run_dir / "state.json")
        self.assertEqual(st2["base_main_sha"], new_main_sha)
        self.assertEqual(st2["phase"], "REVIEW_PLAN")
        self.assertTrue((step_dir / "01-gen-plan-prompt-resume1.out.json").is_file())
        self.assertIn("NEW_BASELINE_PLAN_PROMPT_MARKER", (step_dir / "01-plan-prompt.md").read_text(encoding="utf-8"))
        self.assertIn("NEW_BASELINE_PLAN_PROMPT_MARKER", (step_dir / "02-draft-plan-r1.in.md").read_text(encoding="utf-8"))
        self.assertTrue((step_dir / "02-plan-r1.md").is_file())
        self.assertTrue((step_dir / "03-review-plan-r1.md").is_file())

    def test_escalation_in_review_plan_resumes_in_draft_plan_r2_with_latest_review(self):
        self._prepare_resolved_gate_for_3_1()
        engine = PipelineEngine(self.cfg, self._make_deps())
        run_dir = self._run_step_3_1_until_plan_escalation(engine, needs_spec=False)
        step_dir = run_dir / "steps" / "3.1"

        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-RVP\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): answer review_plan escalation"])
        self._git(self.repo, ["push", "origin", "main"])

        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "rvp-d2",
                    "status": "SUCCESS",
                    "response": "# 3.1 方案 r2\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "rvp-rv2",
                    "status": "SUCCESS",
                    "response": "esc2",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": False,
                        "needs_product_decision": True,
                        "findings": [],
                        "review_markdown": "# 第 2 轮审查停下核对\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        st = load_validated_state(run_dir / "state.json")
        self.assertEqual(st["phase"], "REVIEW_PLAN")
        self.assertEqual(st["plan_fix_round"], 0)
        self.assertTrue((step_dir / "02-plan-r2.md").is_file())
        self.assertTrue((step_dir / "03-review-plan-r2.md").is_file())
        r2_in = (step_dir / "02-draft-plan-r2.in.md").read_text(encoding="utf-8")
        self.assertIn("BLOCKING_MARKER_FROM_R1_REVIEW", r2_in)
        self.assertNotIn("GEN_IMPL_PROMPT", r2_in)

    def test_escalation_in_gen_impl_prompt_resumes_in_draft_plan_r2_with_review_and_escalation_reason(self):
        self._prepare_resolved_gate_for_3_1()
        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-g1",
                    "status": "SUCCESS",
                    "response": "ready",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "请输出 3.1 方案。",
                        "escalation_reason": "",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-d1",
                    "status": "SUCCESS",
                    "response": "# 3.1 方案 r1\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-rv1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [
                            {
                                "severity": "NON_BLOCKING",
                                "title": "R1审查记录",
                                "location": "方案",
                                "detail": "REVIEW_R1_NOTE_FOR_GIP_TEST",
                            }
                        ],
                        "review_markdown": "# 第 1 轮审查通过（含 REVIEW_R1_MARKER_FOR_GIP）\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-esc",
                    "status": "SUCCESS",
                    "response": "escalate in gen_impl_prompt",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": False,
                        "needs_product_decision": True,
                        "escalation_reason": "GEN_IMPL_ESC_REASON_MARKER: 拆分子目标时发现错误码归属需用户拍板",
                        "subgoals": [],
                    },
                },
            },
        ])
        engine = PipelineEngine(self.cfg, self._make_deps())
        rc1 = engine.start_new(mode="step", target_step_id="3.1")
        self.assertEqual(rc1, EXIT_CODE_HALT)
        run_dir = (self.runs_root / "latest").resolve()
        step_dir = run_dir / "steps" / "3.1"
        st1 = load_validated_state(run_dir / "state.json")
        self.assertEqual(st1["phase"], "GEN_IMPL_PROMPT")
        self.assertEqual(st1["halt_category"], 2)

        # 答复合入 main 后续跑 -> 回到 DRAFT_PLAN 写出 r2，提示词同时附上 03-review-plan-r1.md 与 04-gen-impl-prompt.out.json 的 escalation_reason
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-GIP\n按错误码 A 处理。\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): answer gen_impl_prompt escalation"])
        self._git(self.repo, ["push", "origin", "main"])

        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-d2",
                    "status": "SUCCESS",
                    "response": "# 3.1 方案 r2（已按决定修订）\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-rv2",
                    "status": "SUCCESS",
                    "response": "pass2",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 第 2 轮审查通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-ready2",
                    "status": "SUCCESS",
                    "response": "ready",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [
                            {"id": "sg1", "title": "实现 3.1", "prompt_markdown": "实现 3.1 并推送。"}
                        ],
                    },
                },
            },
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/GipResumed.java": "class GipResumed {}\n"},
                    "commits": ["feat(link): 实现 3.1 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {
                    "conversation_id": "gip-im1",
                    "status": "SUCCESS",
                    "response": "完成提交。\n\n## 与方案不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gip-vi1",
                    "status": "SUCCESS",
                    "response": "pass",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc2 = engine.resume("latest")
        self.assertEqual(rc2, EXIT_CODE_OK)
        st_done = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_done["status"], "COMPLETED")
        self.assertEqual(st_done["plan_fix_round"], 0)
        self.assertTrue((step_dir / "02-plan-r2.md").is_file())
        self.assertTrue((step_dir / "03-review-plan-r2.md").is_file())
        self.assertTrue((step_dir / "04-gen-impl-prompt-resume1.out.json").is_file())
        draft_r2_in = (step_dir / "02-draft-plan-r2.in.md").read_text(encoding="utf-8")
        self.assertIn("REVIEW_R1_MARKER_FOR_GIP", draft_r2_in)
        self.assertIn("GEN_IMPL_ESC_REASON_MARKER: 拆分子目标时发现错误码归属需用户拍板", draft_r2_in)

    def test_escalation_in_other_pre_impl_phases_halts_with_category_7(self):
        base_sha = self._prepare_resolved_gate_for_3_1()
        (self.repo / "docs/process/decisions.md").write_text("# decisions\n\n## DEC-OTHER-PRE\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "docs(process): advance main"])
        self._git(self.repo, ["push", "origin", "main"])

        run_dir = self.runs_root / "20261216-215000"
        run_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        engine = PipelineEngine(self.cfg, self._make_deps())

        for bad_phase, cat in (("PREFLIGHT", 2), ("DRAFT_PLAN", 1)):
            st = {
                "schema_version": 1,
                "run_id": run_dir.name,
                "mode": "step",
                "status": "HALTED_FOR_USER",
                "step_id": "3.1",
                "phase": bad_phase,
                "plan_fix_round": 0,
                "impl_fix_round": 0,
                "subgoal_index": 0,
                "subgoal_total": 0,
                "req_code": "REQ-BAD-PRE",
                "base_main_sha": base_sha,
                "prev_branch_anchor_sha": base_sha,
                "suite_sha": None,
                "verified_sha": None,
                "pre_restart_pid": None,
                "declared_db_delta": None,
                "completed_steps": [],
                "halt_category": cat,
                "halt_code": "ESCALATE_TO_USER",
                "halt_reason": "unexpected pre-impl escalation",
                "updated_at": "2026-12-16T21:50:00",
            }
            save_validated_state(run_dir / "state.json", st)
            orig_bytes = (run_dir / "state.json").read_bytes()
            err_buf = io.StringIO()
            with contextlib.redirect_stderr(err_buf):
                rc = engine.resume("latest")
            self.assertEqual(rc, EXIT_CODE_HALT)
            self.assertIn("RESUME_ESCALATION_UNEXPECTED_PRE_IMPL_PHASE", err_buf.getvalue())
            self.assertIn("类别7", err_buf.getvalue())
            self.assertEqual((run_dir / "state.json").read_bytes(), orig_bytes)

    def test_review_round2_or_later_halts_when_previous_round_material_is_missing(self):
        """第 2 轮起的复审必须拿到上一版方案与上一轮审查意见；缺任何一份都按第 7 类停下，不调用 agy。"""
        base_sha = self._prepare_resolved_gate_for_3_1()
        prepare_detached_worktree(self.repo, "review-ro", base_sha)
        prepare_step_worktree(self.repo, "3.1", base_sha)
        run_dir = self.runs_root / "20261221-090000-missing-prev"
        step_dir = run_dir / "steps" / "3.1"
        step_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        (step_dir / "01-plan-prompt.md").write_text("请只读出 3.1 方案。\n", encoding="utf-8")
        for r in (1, 2):
            (step_dir / f"02-plan-r{r}.md").write_text(f"# 3.1 方案 r{r}\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
        # 只缺第 1 轮审查意见
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "REVIEW_PLAN",
            "plan_fix_round": 1,
            "impl_fix_round": 0,
            "subgoal_index": 0,
            "subgoal_total": 0,
            "req_code": "REQ-SIM-PREV",
            "base_main_sha": base_sha,
            "prev_branch_anchor_sha": base_sha,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 5,
            "halt_code": "AGY_CALL_FAILED_AFTER_RETRY",
            "halt_reason": "agy 调用重试 1 次后仍失败 (exit=3)",
            "updated_at": "2026-12-21T09:00:00",
        }
        save_validated_state(run_dir / "state.json", st)
        self._write_fake_calls([])
        engine = PipelineEngine(self.cfg, self._make_deps())
        err_buf = io.StringIO()
        with contextlib.redirect_stderr(err_buf):
            rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_HALT)
        st_after = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_after["halt_category"], 7)
        self.assertEqual(st_after["halt_code"], "REVIEW_PLAN_MISSING_PREVIOUS")
        self.assertIn("03-review-plan-r1.md", st_after["halt_reason"])
        self.assertFalse((step_dir / "03-review-plan-r2.in.md").exists())
        recorded = json.loads(self.fake_state_path.read_text(encoding="utf-8")).get("recorded_invocations", [])
        self.assertEqual(recorded, [])

    def test_resume_from_halted_review_plan_r3_after_main_ff_with_opus_quota_fallback_and_direct_memory(self):
        """端到端模拟 20261216-225324 从 REVIEW_PLAN(r3) 停机点在 main 快进合入框架提交后续跑：
        核对基线同步、Opus rc=3 额度耗尽自动切 Carbon、同进程后续阶段直连 Carbon、calls.jsonl/pipeline.log/run-config.json 及辅助文件名兼容。
        """
        old_base_sha = self._prepare_resolved_gate_for_3_1()
        prepare_detached_worktree(self.repo, "review-ro", old_base_sha)
        prepare_step_worktree(self.repo, "3.1", old_base_sha)

        run_dir = self.runs_root / "20261216-225324-sim"
        step_dir = run_dir / "steps" / "3.1"
        step_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")

        (step_dir / "01-plan-prompt.md").write_text("请只读出 3.1 方案。\n", encoding="utf-8")
        for r in (1, 2, 3):
            (step_dir / f"02-plan-r{r}.md").write_text(f"# 3.1 方案 r{r} (base={old_base_sha})\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
        for r in (1, 2):
            (step_dir / f"03-review-plan-r{r}.md").write_text(f"# 3.1 审查 r{r}\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
        # 模拟停机前已留下的 r3 失败产物（绝不可被覆盖）
        orig_r3_out_bytes = b'{"status":"ERROR","error":"Third-party quota reached.","finished_reason":"error"}\n'
        (step_dir / "03-review-plan-r3.in.md").write_text("old r3 prompt\n", encoding="utf-8")
        (step_dir / "03-review-plan-r3.out.json").write_bytes(orig_r3_out_bytes)
        (step_dir / "03-review-plan-r3.err.log").write_text("old err\n", encoding="utf-8")
        (step_dir / "03-review-plan-r3.meta.json").write_text("{}\n", encoding="utf-8")
        (step_dir / "03-review-plan-r3.attempt1.out.json").write_bytes(orig_r3_out_bytes)
        (step_dir / "03-review-plan-r3.attempt1.err.log").write_text("old att1 err\n", encoding="utf-8")
        (step_dir / "03-review-plan-r3.attempt1.meta.json").write_text("{}\n", encoding="utf-8")

        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "REVIEW_PLAN",
            "plan_fix_round": 2,
            "impl_fix_round": 0,
            "subgoal_index": 0,
            "subgoal_total": 0,
            "req_code": "REQ-SIM-012",
            "base_main_sha": old_base_sha,
            "prev_branch_anchor_sha": old_base_sha,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 5,
            "halt_code": "AGY_CALL_FAILED_AFTER_RETRY",
            "halt_reason": "agy 调用重试 1 次后仍失败 (exit=3)",
            "updated_at": "2026-12-16T23:57:36",
        }
        save_validated_state(run_dir / "state.json", st)

        # 模拟 ops-fallback 在 main 上快进合入 2 个框架提交
        (self.repo / "docs/design").mkdir(parents=True, exist_ok=True)
        (self.repo / "docs/design/auto-pipeline.md").write_text("# ops-auto fallback v1\n", encoding="utf-8")
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "ops-auto: commit 1 quota fallback"])
        (self.repo / "docs/design/auto-pipeline.md").write_text("# ops-auto fallback v2\n", encoding="utf-8")
        self._git(self.repo, ["commit", "-am", "ops-auto: [文档] commit 2 sync docs"])
        self._git(self.repo, ["push", "origin", "main"])
        new_main_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])
        self.assertNotEqual(old_base_sha, new_main_sha)

        quota_429_call = {
            "mode": "custom",
            "exit_code": 3,
            "envelope": {
                "conversation_id": "opus-429-r3",
                "status": "ERROR",
                "response": "",
                "error": "Third-party quota reached. Please switch to Gemini models.",
                "finished_reason": "error",
            },
            "stderr": (
                "error: Third-party quota reached.\n"
                'AGY_ERROR: {"short_error":"RESOURCE_EXHAUSTED (code 429): Third-party quota reached.","status":"RESOURCE_EXHAUSTED","error_code":429}\n'
            ),
        }
        self._write_fake_calls([
            # 1. REVIEW_PLAN(r3) 首探 Opus -> 429 额度耗尽
            quota_429_call,
            # 2. REVIEW_PLAN(r3) 自动回退 Carbon -> PASS
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "carbon-rv3",
                    "status": "SUCCESS",
                    "response": "pass r3",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 第 3 轮审查通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            # 3. GEN_IMPL_PROMPT 同进程记忆直连 Carbon -> READY
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "carbon-gi",
                    "status": "SUCCESS",
                    "response": "ready",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [
                            {"id": "sg1", "title": "实现 3.1", "prompt_markdown": "实现 3.1 并推送。"}
                        ],
                    },
                },
            },
            # 4. IMPLEMENT s1 (Carbon)
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/Sim31.java": "class Sim31 {}\n"},
                    "commits": ["feat(link): 实现 3.1 (step 3.1)"],
                    "push": True,
                    "branch": "step-3.1",
                },
                "envelope": {
                    "conversation_id": "carbon-im1",
                    "status": "SUCCESS",
                    "response": "已提交推送。\n\n## 与方案不一致之处\n无\n",
                },
            },
            # 5. VERIFY_IMPL r0 同进程记忆直连 Carbon -> PASS
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "carbon-vi0",
                    "status": "SUCCESS",
                    "response": "pass vi0",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])

        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_OK)
        st_done = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_done["status"], "COMPLETED")
        self.assertEqual(st_done["base_main_sha"], new_main_sha)

        # 旧 r3 产物分毫未改，新调用写到 -resume1 且保留 .quota-primary.*
        self.assertEqual((step_dir / "03-review-plan-r3.out.json").read_bytes(), orig_r3_out_bytes)
        self.assertTrue((step_dir / "03-review-plan-r3-resume1.quota-primary.out.json").is_file())
        self.assertTrue((step_dir / "03-review-plan-r3-resume1.out.json").is_file())
        self.assertTrue((step_dir / "03-review-plan-r3.md").is_file())
        r3_resume_in = (step_dir / "03-review-plan-r3-resume1.in.md").read_text(encoding="utf-8")
        self.assertIn(new_main_sha, r3_resume_in)
        self.assertIn("git merge-base --is-ancestor", r3_resume_in)

        # 核对全流程仅调用 5 次 agy（1 次 Opus 429 + 4 次 Carbon，GEN_IMPL_PROMPT 与 VERIFY_IMPL 未再撞 Opus）
        recorded = json.loads(self.fake_state_path.read_text(encoding="utf-8"))["recorded_invocations"]
        self.assertEqual(len(recorded), 5)
        self.assertIn("claude-opus-5-5-high", recorded[0]["argv"])
        for idx in (1, 2, 3, 4):
            self.assertIn("gemini-4-carbon-high", recorded[idx]["argv"])

        # 核对 calls.jsonl 与 pipeline.log
        call_lines = [
            json.loads(ln)
            for ln in (run_dir / "calls.jsonl").read_text(encoding="utf-8").splitlines()
            if ln.strip()
        ]
        review_calls = [c for c in call_lines if c["phase"] in ("REVIEW_PLAN(r3)", "GEN_IMPL_PROMPT", "VERIFY_IMPL(r0)")]
        self.assertEqual(len(review_calls), 3)
        for c in review_calls:
            self.assertEqual(c["model"], "gemini-4-carbon-high")
            self.assertEqual(c["fallback_from"], "claude-opus-5-5-high")
        impl_calls = [c for c in call_lines if c["phase"].startswith("IMPLEMENT(")]
        self.assertEqual(len(impl_calls), 1)
        self.assertEqual(impl_calls[0]["model"], "gemini-4-carbon-high")
        self.assertNotIn("fallback_from", impl_calls[0])
        self.assertIn("额度耗尽，已自动回退至 gemini-4-carbon-high", (run_dir / "pipeline.log").read_text(encoding="utf-8"))

        # 核对 _extract_triggering_gen_impl_escalation_reason 兼容 .quota-primary[N].out.json 且白名单拦截未知文件名
        (step_dir / "04-gen-impl-prompt.quota-primary.out.json").write_text('{"status":"ERROR"}\n', encoding="utf-8")
        (step_dir / "04-gen-impl-prompt.quota-primary2.out.json").write_text('{"status":"ERROR"}\n', encoding="utf-8")
        self.assertIsNone(
            auto_pipeline_cli._extract_triggering_gen_impl_escalation_reason(step_dir, require_present=False)
        )
        (step_dir / "04-gen-impl-prompt.bogus.out.json").write_text("{}\n", encoding="utf-8")
        with self.assertRaises(PipelineHaltError) as ctx_bogus:
            auto_pipeline_cli._extract_triggering_gen_impl_escalation_reason(step_dir, require_present=False)
        self.assertEqual(ctx_bogus.exception.code, "GEN_IMPL_ARTIFACT_FILENAME_INVALID")
        (step_dir / "04-gen-impl-prompt.bogus.out.json").unlink()

        # 核对新开运行 run-config.json 包含 reviewer_fallback_model
        dry_run_dir, _ = engine._init_new_run("dry-run-step", "3.0", suffix="-cfgcheck")
        run_cfg = json.loads((dry_run_dir / "run-config.json").read_text(encoding="utf-8"))
        self.assertEqual(run_cfg["reviewer_model"], "claude-opus-5-5-high")
        self.assertEqual(run_cfg["reviewer_fallback_model"], "gemini-4-carbon-high")
        self.assertEqual(run_cfg["implementer_model"], "gemini-4-carbon-high")

    def test_merge_stage_3_dual_metric_x0_transition_and_resume_from_3_0_gen_plan_prompt(self):
        # 预置语言用例目录：已注册 TC-LEX (3 例)；解决门禁并配置 3.0 allow_paths 放行新增未注册 TC-LINK.json
        lang_dir = self.repo / "server" / "src" / "test" / "resources" / "lang"
        lang_dir.mkdir(parents=True, exist_ok=True)
        (lang_dir / "TC-LEX.json").write_text(
            json.dumps({
                "group": "TC-LEX",
                "cases": [{"id": "TC-LEX-01"}, {"id": "TC-LEX-02"}, {"id": "TC-LEX-03"}],
            }),
            encoding="utf-8",
        )
        q = {
            "schema_version": 1,
            "items": [
                {"id": "gate-stage-2-retro", "kind": "USER_DECISION_GATE", "title": "门禁", "status": "RESOLVED"},
                {
                    "id": "3.0",
                    "kind": "PLAN_STEP",
                    "title": "用例设计",
                    "allow_paths": ["docs/tests/**", "server/src/test/resources/lang/TC-LINK.json"],
                },
                {"id": "milestone-3", "kind": "MILESTONE_GATE", "title": "阶段 3 里程碑", "status": "OPEN"},
            ],
        }
        (self.repo / "docs/process/pipeline-queue.json").write_text(
            json.dumps(q, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "seed TC-LEX and resolve gate"])
        self._git(self.repo, ["push", "origin", "main"])
        old_base_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

        # 启动模拟 8080 验证台 HTTP 服务（动态控制 treeTotal / runTotal / runPassed / runFailed）
        wb_mock_state = {"health_status": 200, "tree_total": 3, "run_total": 3, "run_passed": 3, "run_failed": 0}

        class _WorkbenchHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                return

            def do_GET(self):
                if self.path == "/api/health":
                    body = json.dumps({"status": "UP"}).encode("utf-8")
                    self.send_response(wb_mock_state["health_status"])
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                if self.path == "/api/workbench/tree":
                    body = json.dumps({"root": {"id": "root", "totalCases": wb_mock_state["tree_total"]}}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                self.send_response(404)
                self.end_headers()

            def do_POST(self):
                if self.path == "/api/workbench/run":
                    length = int(self.headers.get("Content-Length", "0"))
                    if length > 0:
                        _ = self.rfile.read(length)
                    body = json.dumps({
                        "nodeId": "root",
                        "totalCases": wb_mock_state["run_total"],
                        "passedCases": wb_mock_state["run_passed"],
                        "failedCases": wb_mock_state["run_failed"],
                    }).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                self.send_response(404)
                self.end_headers()

        httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _WorkbenchHandler)
        port = httpd.server_address[1]
        api_base = f"http://127.0.0.1:{port}"
        srv_thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        srv_thread.start()
        try:
            # 1. 直接单测 run_merge_stage_3 的反例与正例
            m3_dir = self.tmp_root / "m3_unit"
            cc_8_cmd = [
                sys.executable,
                "-c",
                "print('用例组 2 个，用例 8 个，矩阵格子 8 个\\n全部通过')",
            ]
            # 反例 A：Java 已注册数 (3) > casecheck 全仓数 (2) -> MERGE_REGISTERED_EXCEEDS_CASECHECK
            with self.assertRaises(PipelineHaltError) as c_exc:
                run_merge_stage_3(
                    self.cfg,
                    step_id="3.0",
                    req_code=None,
                    base_main_sha=old_base_sha,
                    verified_sha=old_base_sha,
                    pre_restart_db=self.fake_db_snap,
                    has_new_migrations=False,
                    declared_db_delta=None,
                    step_dir=m3_dir,
                    casecheck_cmd=[sys.executable, "-c", "print('用例组 1 个，用例 2 个\\n全部通过')"],
                    registered_groups_override=["TC-LEX"],
                    api_base_override=api_base,
                    skip_live_db_and_ticket=True,
                )
            self.assertEqual(c_exc.exception.code, "MERGE_REGISTERED_EXCEEDS_CASECHECK")

            # 反例 B：验证台 tree_total (8) != Java 已注册数 (3) -> MERGE_TREE_CASES_MISMATCH
            wb_mock_state["tree_total"] = 8
            with self.assertRaises(PipelineHaltError) as c_tree:
                run_merge_stage_3(
                    self.cfg,
                    step_id="3.0",
                    req_code=None,
                    base_main_sha=old_base_sha,
                    verified_sha=old_base_sha,
                    pre_restart_db=self.fake_db_snap,
                    has_new_migrations=False,
                    declared_db_delta=None,
                    step_dir=m3_dir,
                    casecheck_cmd=cc_8_cmd,
                    registered_groups_override=["TC-LEX"],
                    api_base_override=api_base,
                    skip_live_db_and_ticket=True,
                )
            self.assertEqual(c_tree.exception.code, "MERGE_TREE_CASES_MISMATCH")
            wb_mock_state["tree_total"] = 3

            # 反例 C：验证台运行存在失败用例 -> MERGE_WORKBENCH_CASES_FAILED
            wb_mock_state["run_failed"] = 1
            wb_mock_state["run_passed"] = 2
            with self.assertRaises(PipelineHaltError) as c_run:
                run_merge_stage_3(
                    self.cfg,
                    step_id="3.0",
                    req_code=None,
                    base_main_sha=old_base_sha,
                    verified_sha=old_base_sha,
                    pre_restart_db=self.fake_db_snap,
                    has_new_migrations=False,
                    declared_db_delta=None,
                    step_dir=m3_dir,
                    casecheck_cmd=cc_8_cmd,
                    registered_groups_override=["TC-LEX"],
                    api_base_override=api_base,
                    skip_live_db_and_ticket=True,
                )
            self.assertEqual(c_run.exception.code, "MERGE_WORKBENCH_CASES_FAILED")
            wb_mock_state["run_failed"] = 0
            wb_mock_state["run_passed"] = 3

            # 2. 端到端复刻真实 20261217-112424 停机现场：
            #    mode="run", step_id="3.0", phase="GEN_PLAN_PROMPT", halt_category=2,
            #    .worktrees/step-3.0 与 .worktrees/review-ro 位于 old_base_sha，01-plan-prompt.md 尚未生成；
            #    随后 main 快进合入双口径修复提交，执行 --resume latest 完整跑通 3.0（含真实 run_merge_stage_3 双口径校验）并到达 milestone-3 门禁！
            prepare_detached_worktree(self.repo, "review-ro", old_base_sha)
            prepare_step_worktree(self.repo, "3.0", old_base_sha)
            run_dir = self.runs_root / "20261217-112424"
            step_dir = run_dir / "steps" / "3.0"
            step_dir.mkdir(parents=True, exist_ok=True)
            if (self.runs_root / "latest").is_symlink() or (self.runs_root / "latest").exists():
                (self.runs_root / "latest").unlink()
            os.symlink(run_dir.name, self.runs_root / "latest")

            (step_dir / "01-gen-plan-prompt.out.json").write_text(
                json.dumps({
                    "conversation_id": "esc-3-0",
                    "status": "SUCCESS",
                    "response": "escalate",
                    "structured_output": {
                        "verdict": "ESCALATE_USER",
                        "needs_spec_change": False,
                        "needs_product_decision": True,
                        "plan_prompt_markdown": "",
                        "escalation_reason": "x.0 未注册用例合入阻断",
                    },
                }),
                encoding="utf-8",
            )
            save_validated_state(
                run_dir / "state.json",
                {
                    "schema_version": 1,
                    "run_id": run_dir.name,
                    "mode": "run",
                    "status": "HALTED_FOR_USER",
                    "step_id": "3.0",
                    "phase": "GEN_PLAN_PROMPT",
                    "plan_fix_round": 0,
                    "impl_fix_round": 0,
                    "subgoal_index": 0,
                    "subgoal_total": 0,
                    "req_code": "REQ-20261217-004",
                    "base_main_sha": old_base_sha,
                    "prev_branch_anchor_sha": old_base_sha,
                    "suite_sha": None,
                    "verified_sha": None,
                    "pre_restart_pid": None,
                    "declared_db_delta": None,
                    "completed_steps": ["gate-stage-2-retro"],
                    "halt_category": 2,
                    "halt_code": "ESCALATE_TO_USER",
                    "halt_reason": "[GEN_PLAN_PROMPT] x.0 未注册用例合入阻断",
                    "updated_at": "2026-12-17T11:36:14",
                },
            )

            # main 快进合入 ops-x0-cases 修复提交
            (self.repo / "docs/process/decisions.md").write_text("# DEC-20261217-01\n", encoding="utf-8")
            self._git(self.repo, ["commit", "-am", "ops-auto: dual-metric workbench check"])
            self._git(self.repo, ["push", "origin", "main"])
            new_main_sha = self._git_out(self.repo, ["rev-parse", "HEAD"])

            new_tc_link_json = json.dumps({
                "group": "TC-LINK",
                "cases": [{"id": f"TC-LINK-0{i}"} for i in range(1, 6)],
            })
            self._write_fake_calls([
                # 1. GEN_PLAN_PROMPT (-resume1) -> READY
                {
                    "mode": "ok",
                    "envelope": {
                        "conversation_id": "g30",
                        "status": "SUCCESS",
                        "response": "ready",
                        "structured_output": {
                            "verdict": "READY",
                            "needs_spec_change": False,
                            "needs_product_decision": False,
                            "plan_prompt_markdown": "请输出 3.0 用例设计方案。",
                            "escalation_reason": "",
                        },
                    },
                },
                # 2. DRAFT_PLAN r1
                {
                    "mode": "ok",
                    "envelope": {
                        "conversation_id": "d30",
                        "status": "SUCCESS",
                        "response": "# 3.0 方案\n\n## 与提示不一致之处\n无\n",
                    },
                },
                # 3. REVIEW_PLAN r1 -> PASS
                {
                    "mode": "ok",
                    "envelope": {
                        "conversation_id": "rv30",
                        "status": "SUCCESS",
                        "response": "pass",
                        "structured_output": {
                            "verdict": "PASS",
                            "needs_spec_change": False,
                            "needs_product_decision": False,
                            "findings": [],
                            "review_markdown": "# 3.0 方案审查通过\n\n## 与提示不一致之处\n无\n",
                        },
                    },
                },
                # 4. GEN_IMPL_PROMPT -> READY
                {
                    "mode": "ok",
                    "envelope": {
                        "conversation_id": "gi30",
                        "status": "SUCCESS",
                        "response": "ready",
                        "structured_output": {
                            "verdict": "READY",
                            "needs_spec_change": False,
                            "needs_product_decision": False,
                            "escalation_reason": "",
                            "subgoals": [
                                {"id": "sg1", "title": "编写 3.0 用例", "prompt_markdown": "新增 TC-LINK.json 并推送。"}
                            ],
                        },
                    },
                },
                # 5. IMPLEMENT s1：仅新增未注册 TC-LINK.json (5 例)，不改 Java 注册表
                {
                    "mode": "ok",
                    "git_actions": {
                        "write_files": {"server/src/test/resources/lang/TC-LINK.json": new_tc_link_json},
                        "commits": ["test(lang): 新增阶段 3 TC-LINK 用例集 (step 3.0)"],
                        "push": True,
                        "branch": "step-3.0",
                    },
                    "envelope": {
                        "conversation_id": "im30",
                        "status": "SUCCESS",
                        "response": "已提交推送 3.0 用例。\n\n## 与方案不一致之处\n无\n",
                    },
                },
                # 6. VERIFY_IMPL r0 -> PASS
                {
                    "mode": "ok",
                    "envelope": {
                        "conversation_id": "vi30",
                        "status": "SUCCESS",
                        "response": "pass",
                        "structured_output": {
                            "verdict": "PASS",
                            "needs_spec_change": False,
                            "needs_product_decision": False,
                            "findings": [],
                            "fix_subgoals": [],
                            "declared_db_delta": None,
                            "review_markdown": "# 3.0 核验通过\n\n## 与提示不一致之处\n无\n",
                        },
                    },
                },
            ])

            deps = self._make_deps()
            deps.merge_stage_3_fn = lambda cfg, **kw: run_merge_stage_3(
                cfg,
                **kw,
                casecheck_cmd=cc_8_cmd,
                registered_groups_override=["TC-LEX"],
                api_base_override=api_base,
                skip_live_db_and_ticket=True,
            )
            engine = PipelineEngine(self.cfg, deps)
            rc = engine.resume("latest")
            self.assertEqual(rc, EXIT_CODE_GATE)

            st_after = load_validated_state(run_dir / "state.json")
            self.assertIn("3.0", st_after["completed_steps"])
            self.assertEqual(st_after["step_id"], "milestone-3")
            self.assertEqual(st_after["halt_code"], "QUEUE_GATE_OPEN")
            self.assertTrue((step_dir / "01-gen-plan-prompt-resume1.out.json").is_file())
            m3_json = json.loads((step_dir / "08-merge-stage3.json").read_text(encoding="utf-8"))
            self.assertEqual(m3_json["derived_casecheck_total_cases"], 8)
            self.assertEqual(m3_json["derived_registered_total_cases"], 3)
            self.assertEqual(m3_json["workbench_tree_total_cases"], 3)
            self.assertEqual(m3_json["workbench_run"]["passedCases"], 3)
            self.assertEqual(m3_json["workbench_run"]["failedCases"], 0)
            self.assertNotEqual(self._git_out(self.repo, ["rev-parse", "main"]), new_main_sha)
        finally:
            httpd.shutdown()
            httpd.server_close()

    def test_resume_from_halted_milestone_3_gate_advances_into_stage_4_and_injects_stage3_retro(self):
        """模拟 20261217-112424 停在 milestone-3 (QUEUE_GATE_OPEN, base_main_sha=None) 后：
        main 快进合入 stage-3.md 并标记 milestone-3=RESOLVED + 续排 4.0 -> milestone-4(OPEN)，
        执行 --resume latest 自动跳过已完成步骤、放行 milestone-3、注入 stage-3.md 必读项推进 4.0 并停在 milestone-4。"""
        _, plan_rel = discover_spec_and_plan(self.repo)
        plan_p = self.repo / plan_rel
        plan_p.write_text(
            plan_p.read_text(encoding="utf-8")
            + "| 4.0 | 本阶段测试用例设计与评审，包括假 AI 脚本的格式 | 覆盖矩阵没有空格 | 五、六 |\n",
            encoding="utf-8",
        )
        (self.repo / "docs/milestones/stage-3.md").write_text("## 4. C 部分：阶段 3 复盘结论\n", encoding="utf-8")
        q_stage4 = {
            "schema_version": 1,
            "items": [
                {"id": "gate-stage-2-retro", "kind": "USER_DECISION_GATE", "title": "前置门禁", "status": "RESOLVED"},
                {"id": "3.0", "kind": "PLAN_STEP", "title": "阶段 3 用例设计", "allow_paths": ["docs/tests/**"]},
                {"id": "3.1", "kind": "PLAN_STEP", "title": "执行记录"},
                {"id": "milestone-3", "kind": "MILESTONE_GATE", "title": "阶段 3 里程碑验证与复盘", "status": "RESOLVED"},
                {
                    "id": "4.0",
                    "kind": "PLAN_STEP",
                    "title": "阶段 4 用例设计",
                    "allow_paths": ["docs/tests/**"],
                },
                {"id": "milestone-4", "kind": "MILESTONE_GATE", "title": "阶段 4 里程碑验证与复盘", "status": "OPEN"},
            ],
        }
        (self.repo / "docs/process/pipeline-queue.json").write_text(
            json.dumps(q_stage4, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        self._git(self.repo, ["add", "-A"])
        self._git(self.repo, ["commit", "-m", "ops-auto: 完成 milestone-3 并续排阶段 4"])
        self._git(self.repo, ["push", "origin", "main"])
        pre_s4_main = self._git_out(self.repo, ["rev-parse", "main"])

        run_id = "20261217-112424-sim"
        run_dir = self.runs_root / run_id
        run_dir.mkdir(parents=True, exist_ok=True)
        latest_link = self.runs_root / "latest"
        if latest_link.is_symlink() or latest_link.exists():
            latest_link.unlink()
        latest_link.symlink_to(run_dir)

        halted_state = {
            "schema_version": 1,
            "run_id": run_id,
            "mode": "run",
            "status": "HALTED_FOR_USER",
            "step_id": "milestone-3",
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
            "completed_steps": ["gate-stage-2-retro", "3.0", "3.1"],
            "halt_category": 6,
            "halt_code": "QUEUE_GATE_OPEN",
            "halt_reason": "到达队列门禁 milestone-3 (MILESTONE_GATE: 阶段 3 里程碑验证与复盘)，状态为 OPEN，停下等待用户把关",
            "updated_at": "2026-12-18T12:15:44",
        }
        save_validated_state(run_dir / "state.json", halted_state)

        self._write_fake_calls([
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gp40",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "plan_prompt_markdown": "请设计阶段 4 用例。",
                        "escalation_reason": "",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "dp40",
                    "status": "SUCCESS",
                    "response": "# 4.0 方案\n\n## 与提示不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "rp40",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "review_markdown": "# 4.0 方案通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "gi40",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "READY",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "escalation_reason": "",
                        "subgoals": [{"id": "sg1", "title": "补充 4.0 测试说明", "prompt_markdown": "更新 docs/tests/README.md"}],
                    },
                },
            },
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"docs/tests/README.md": "# tests + stage 4\n"},
                    "commits": ["test(stage4): 补充阶段 4 测试说明 (step 4.0)"],
                    "push": True,
                    "branch": "step-4.0",
                },
                "envelope": {
                    "conversation_id": "im40",
                    "status": "SUCCESS",
                    "response": "已完成 4.0。\n\n## 与方案不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "vi40",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 4.0 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])

        engine = PipelineEngine(self.cfg, self._make_deps())
        rc = engine.resume("latest")
        self.assertEqual(rc, EXIT_CODE_GATE)

        st_after = load_validated_state(run_dir / "state.json")
        self.assertIn("milestone-3", st_after["completed_steps"])
        self.assertIn("4.0", st_after["completed_steps"])
        self.assertEqual(st_after["step_id"], "milestone-4")
        self.assertEqual(st_after["halt_code"], "QUEUE_GATE_OPEN")
        self.assertNotEqual(self._git_out(self.repo, ["rev-parse", "main"]), pre_s4_main)

        gp_in = (run_dir / "steps" / "4.0" / "01-gen-plan-prompt.in.md").read_text(encoding="utf-8")
        self.assertIn("docs/milestones/stage-2.md", gp_in)
        self.assertIn("docs/milestones/stage-3.md", gp_in)

    def test_accept_rebuilt_branch_verifies_patch_ids_rejects_tamper_and_resumes_remaining_subgoal(self):
        """DEC-20261231-01 & R14：实施中途 main 快进前进后，普通 --resume 拒绝，篡改补丁被拒，cherry-pick 补丁一致通过并跑完剩余子目标。"""
        old_base_sha = self._prepare_resolved_gate_for_3_1()
        step_wt, branch = prepare_step_worktree(self.repo, "3.1", old_base_sha)
        (step_wt / "server/src/main/java/Part1.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/Part1.java").write_text("class Part1 { int v = 1; }\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "step 3.1(1/2): add Part1"])
        c1_old = self._git_out(step_wt, ["rev-parse", "HEAD"])
        self._git(step_wt, ["push", "-u", "origin", branch])

        run_dir = self.runs_root / "20261231-032700"
        step_dir = run_dir / "steps" / "3.1"
        step_dir.mkdir(parents=True)
        os.symlink(run_dir.name, self.runs_root / "latest")
        (step_dir / "02-plan-r1.md").write_text("# plan 3.1\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
        (step_dir / "03-review-plan-r1.md").write_text("# rev 3.1\n\n## 与提示不一致之处\n无\n", encoding="utf-8")
        (step_dir / "03-review-plan-r1.out.json").write_text(
            json.dumps({"structured_output": {"verdict": "PASS"}}),
            encoding="utf-8",
        )
        (step_dir / "04-impl-subgoals.json").write_text(
            json.dumps({
                "subgoals": [
                    {"id": "s1", "title": "Part1", "prompt_markdown": "实现 Part1"},
                    {"id": "s2", "title": "Part2", "prompt_markdown": "实现 Part2"},
                ]
            }),
            encoding="utf-8",
        )
        st = {
            "schema_version": 1,
            "run_id": run_dir.name,
            "mode": "step",
            "status": "HALTED_FOR_USER",
            "step_id": "3.1",
            "phase": "IMPLEMENT",
            "plan_fix_round": 0,
            "impl_fix_round": 0,
            "subgoal_index": 1,
            "subgoal_total": 2,
            "req_code": "REQ-20261231-001",
            "base_main_sha": old_base_sha,
            "prev_branch_anchor_sha": c1_old,
            "suite_sha": None,
            "verified_sha": None,
            "pre_restart_pid": None,
            "declared_db_delta": None,
            "completed_steps": [],
            "halt_category": 5,
            "halt_code": "AGY_CALL_FAILED_AFTER_RETRY",
            "halt_reason": "loadCodeAssist: EOF",
            "updated_at": "2026-12-31T03:27:58",
        }
        save_validated_state(run_dir / "state.json", st)

        # main 快进合入一条框架改进提交
        (self.repo / "scripts/auto_pipeline/config.py").write_text("# cfg + retry\n", encoding="utf-8")
        self._git(self.repo, ["add", "scripts/auto_pipeline/config.py"])
        self._git(self.repo, ["commit", "-m", "ops-auto: add delayed retry"])
        self._git(self.repo, ["push", "origin", "main"])
        new_main_sha = self._git_out(self.repo, ["rev-parse", "main"])

        engine = PipelineEngine(self.cfg, self._make_deps())

        # 1. 反例：不带 --accept-rebuilt-branch 时拒绝自动续跑（R14 不自动重建）
        rc_plain = engine.resume("latest", accept_rebuilt_branch=False)
        self.assertEqual(rc_plain, EXIT_CODE_HALT)
        self.assertEqual(load_validated_state(run_dir / "state.json")["base_main_sha"], old_base_sha)

        # 2. 反例：若重建分支篡改了补丁内容（patch-id 不同），--accept-rebuilt-branch 拒绝并保持原 state.json
        remove_worktree_if_exists(self.repo, step_wt, force=True)
        self._git(self.repo, ["push", "origin", "--delete", branch])
        self._git(self.repo, ["branch", "-D", branch])
        step_wt, _ = prepare_step_worktree(self.repo, "3.1", new_main_sha)
        (step_wt / "server/src/main/java/Part1.java").parent.mkdir(parents=True, exist_ok=True)
        (step_wt / "server/src/main/java/Part1.java").write_text("class Part1 { int v = 999; }\n", encoding="utf-8")
        self._git(step_wt, ["add", "-A"])
        self._git(step_wt, ["commit", "-m", "step 3.1(1/2): add Part1"])
        self._git(step_wt, ["push", "-u", "origin", branch])
        rc_tamper = engine.resume("latest", accept_rebuilt_branch=True)
        self.assertEqual(rc_tamper, EXIT_CODE_HALT)
        self.assertEqual(load_validated_state(run_dir / "state.json")["base_main_sha"], old_base_sha)

        # 3. 正例：按 R14 从最新 main 新建分支并 cherry-pick c1_old（patch-id 相同），且子目标 2 经历 2 次 loadCodeAssist EOF 延迟重试后成功合入
        remove_worktree_if_exists(self.repo, step_wt, force=True)
        self._git(self.repo, ["push", "origin", "--delete", branch])
        self._git(self.repo, ["branch", "-D", branch])
        step_wt, _ = prepare_step_worktree(self.repo, "3.1", new_main_sha)
        self._git(step_wt, ["cherry-pick", c1_old])
        c1_new = self._git_out(step_wt, ["rev-parse", "HEAD"])
        self._git(step_wt, ["push", "-u", "origin", branch])

        elig_eof = 'error: Eligibility check failed: Post "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist": EOF\n'
        self._write_fake_calls([
            {"mode": "exit_1", "stderr": elig_eof},
            {"mode": "exit_1", "stderr": elig_eof},
            {
                "mode": "ok",
                "git_actions": {
                    "write_files": {"server/src/main/java/Part2.java": "class Part2 {}\n"},
                    "commits": ["step 3.1(2/2): add Part2"],
                    "push": True,
                    "branch": branch,
                },
                "envelope": {
                    "conversation_id": "im-s2",
                    "status": "SUCCESS",
                    "response": "完成子目标 2。\n\n## 与方案不一致之处\n无\n",
                },
            },
            {
                "mode": "ok",
                "envelope": {
                    "conversation_id": "vi-31",
                    "status": "SUCCESS",
                    "response": "ok",
                    "structured_output": {
                        "verdict": "PASS",
                        "needs_spec_change": False,
                        "needs_product_decision": False,
                        "findings": [],
                        "fix_subgoals": [],
                        "declared_db_delta": None,
                        "review_markdown": "# 3.1 核验通过\n\n## 与提示不一致之处\n无\n",
                    },
                },
            },
        ])
        rc_ok = engine.resume("latest", accept_rebuilt_branch=True)
        self.assertEqual(rc_ok, EXIT_CODE_OK)
        st_done = load_validated_state(run_dir / "state.json")
        self.assertEqual(st_done["status"], "COMPLETED")
        self.assertEqual(st_done["base_main_sha"], new_main_sha)
        self.assertNotEqual(c1_new, c1_old)
        self.assertTrue((self.repo / "server/src/main/java/Part1.java").is_file())
        self.assertTrue((self.repo / "server/src/main/java/Part2.java").is_file())


if __name__ == "__main__":
    unittest.main()
