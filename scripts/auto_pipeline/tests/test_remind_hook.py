#!/usr/bin/env python3
"""提交 6 最小测试：验证 remind_requirement.py 在自动推进环境与交互会话环境下的输出差异。"""

from __future__ import annotations

import json
import os
import pathlib
import subprocess
import sys
import unittest

SCRIPTS_DIR = pathlib.Path(__file__).resolve().parents[2]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from auto_pipeline.worktrees import safe_remove_tmp_baton_dir

HOOK_SCRIPT = SCRIPTS_DIR.parent / ".agents" / "hooks" / "remind_requirement.py"


class TestRemindRequirementHook(unittest.TestCase):
    def setUp(self):
        self.tmp_dir = pathlib.Path(f"/tmp/baton-pipeline-test-hook-{os.getpid()}")
        safe_remove_tmp_baton_dir(self.tmp_dir)
        self.tmp_dir.mkdir(parents=True, exist_ok=True)
        self.state_path = self.tmp_dir / "hook-state.json"

    def tearDown(self):
        safe_remove_tmp_baton_dir(self.tmp_dir)

    def test_auto_pipeline_env_suppresses_injection_while_interactive_injects(self):
        sample_input = json.dumps({
            "conversationId": "conv-hook-test-001",
            "lastUserInput": "请实现新的执行记录模块",
        })

        # 1. 自动推进环境 (BATON_AUTO_PIPELINE=1)：直接输出 {}，且不写状态文件
        env_auto = os.environ.copy()
        env_auto["BATON_AUTO_PIPELINE"] = "1"
        env_auto["BATON_REQ_HOOK_STATE_PATH"] = str(self.state_path)
        env_auto["PYTHONDONTWRITEBYTECODE"] = "1"
        r_auto = subprocess.run(
            [sys.executable, "-I", str(HOOK_SCRIPT)],
            input=sample_input,
            env=env_auto,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            check=True,
        )
        self.assertEqual(json.loads(r_auto.stdout.strip()), {})
        self.assertFalse(self.state_path.exists(), "自动推进模式下不应写入钩子状态文件")

        # 2. 交互会话环境（无 BATON_AUTO_PIPELINE）：照常注入需求登记提醒并记录去重状态
        env_inter = os.environ.copy()
        env_inter.pop("BATON_AUTO_PIPELINE", None)
        env_inter["BATON_REQ_HOOK_STATE_PATH"] = str(self.state_path)
        env_inter["PYTHONDONTWRITEBYTECODE"] = "1"
        r_inter = subprocess.run(
            [sys.executable, "-I", str(HOOK_SCRIPT)],
            input=sample_input,
            env=env_inter,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            check=True,
        )
        out_obj = json.loads(r_inter.stdout.strip())
        self.assertIn("injectSteps", out_obj)
        sys_msg = out_obj["injectSteps"][0]["systemMessage"]["systemMessage"]
        self.assertIn("[Baton 需求登记提醒]", sys_msg)
        self.assertTrue(self.state_path.is_file())


if __name__ == "__main__":
    unittest.main()
