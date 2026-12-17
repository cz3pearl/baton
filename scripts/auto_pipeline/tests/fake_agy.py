#!/usr/bin/env python3
"""单元测试专用假 agy 可执行脚本（不调用真实模型）。

通过环境变量 FAKE_AGY_STATE_FILE 指定 JSON 控制剧本文件：
{
  "calls": [
    {
      "mode": "ok" | "exit_3" | "exit_1" | "sleep" | "status_error" | "non_json" | "git_commit_push",
      "sleep_sec": 10,
      "spawn_child_pid_file": "/tmp/...",
      "envelope": {...},
      "git_actions": {
        "write_files": {"rel/path.txt": "content"},
        "delete_files": ["rel/path.txt"],
        "rename_files": [["old/path", "new/path"]],
        "untracked_files": {"dirty.tmp": "x"},
        "modified_unstaged": {"rel/path.txt": "dirty"},
        "commits": ["feat: step 3.1 commit"],
        "amend": false,
        "push": true,
        "force_push": false,
        "branch": "step-3.1"
      }
    }
  ]
}
若 calls 列表有多项，每次调用按计数器消费下一项；超出长度时消费最后一项。
"""

import json
import os
import pathlib
import subprocess
import sys
import time


def _do_git_actions(cwd: pathlib.Path, actions: dict) -> None:
    for old_rel, new_rel in actions.get("rename_files", []):
        (cwd / new_rel).parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git", "-C", str(cwd), "mv", old_rel, new_rel], check=True)

    for del_rel in actions.get("delete_files", []):
        subprocess.run(["git", "-C", str(cwd), "rm", "-f", del_rel], check=True)

    for rel, content in actions.get("write_files", {}).items():
        p = cwd / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        subprocess.run(["git", "-C", str(cwd), "add", "--", rel], check=True)

    commits = actions.get("commits", [])
    for idx, msg in enumerate(commits):
        if idx > 0:
            extra_rel = f"extra_commit_{idx}.txt"
            (cwd / extra_rel).write_text(f"extra {idx}\n", encoding="utf-8")
            subprocess.run(["git", "-C", str(cwd), "add", "--", extra_rel], check=True)
        commit_cmd = ["git", "-C", str(cwd), "commit", "--allow-empty", "-m", msg]
        if actions.get("amend") and idx == 0:
            commit_cmd.insert(4, "--amend")
        subprocess.run(commit_cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    if actions.get("push"):
        br = actions.get("branch")
        push_cmd = ["git", "-C", str(cwd), "push"]
        if actions.get("force_push"):
            push_cmd.append("--force")
        push_cmd.extend(["-u", "origin", br])
        subprocess.run(push_cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    for rel, content in actions.get("untracked_files", {}).items():
        p = cwd / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")

    for rel, content in actions.get("modified_unstaged", {}).items():
        p = cwd / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")


def main() -> int:
    # 支持 --version 与 models 子命令以便测试 --selftest 逻辑
    args = sys.argv[1:]
    if "--version" in args:
        print("agy version 1.5.31-fake")
        return 0
    if args and args[0] == "models":
        print("claude-opus-5-5-high\ngemini-4-carbon-high")
        return 0

    state_file = os.environ.get("FAKE_AGY_STATE_FILE", "")
    if not state_file or not os.path.isfile(state_file):
        sys.stderr.write("FAKE_AGY_STATE_FILE missing\n")
        return 2

    state_path = pathlib.Path(state_file)
    data = json.loads(state_path.read_text(encoding="utf-8"))
    idx = int(data.get("cursor", 0))
    calls = data.get("calls", [])
    if not calls:
        sys.stderr.write("FAKE_AGY_STATE_FILE has empty calls\n")
        return 2

    spec = calls[idx] if idx < len(calls) else calls[-1]
    data["cursor"] = idx + 1
    data.setdefault("recorded_invocations", []).append({
        "cwd": os.getcwd(),
        "argv": args,
        "env_auto": os.environ.get("BATON_AUTO_PIPELINE"),
        "env_nobc": os.environ.get("PYTHONDONTWRITEBYTECODE"),
    })
    state_path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    if "git_actions" in spec:
        _do_git_actions(pathlib.Path(os.getcwd()), spec["git_actions"])

    mode = spec.get("mode", "ok")
    if mode == "sleep":
        child_pid_file = spec.get("spawn_child_pid_file")
        child = None
        if child_pid_file:
            child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
            pathlib.Path(child_pid_file).write_text(str(child.pid), encoding="utf-8")
        time.sleep(float(spec.get("sleep_sec", 30)))
        if child is not None:
            child.terminate()
        return 0
    if mode == "exit_3":
        sys.stderr.write("AGY_ERROR: print timeout exceeded\n")
        return 3
    if mode == "exit_1":
        sys.stderr.write(spec.get("stderr", "AGY_ERROR: transient network error\n"))
        return 1
    if mode == "non_json":
        sys.stdout.write("THIS IS NOT JSON OUTPUT\n")
        return 0
    if mode == "status_error":
        env = {
            "conversation_id": "fake-conv-err",
            "status": "ERROR",
            "response": "",
            "error": "rate limit exceeded",
        }
        sys.stdout.write(json.dumps(env, ensure_ascii=False) + "\n")
        return 0
    if mode == "custom":
        if "stdout" in spec:
            sys.stdout.write(spec["stdout"])
        elif "envelope" in spec:
            sys.stdout.write(json.dumps(spec["envelope"], ensure_ascii=False) + "\n")
        if "stderr" in spec:
            sys.stderr.write(spec["stderr"])
        return int(spec.get("exit_code", 0))

    envelope = spec.get("envelope") or {
        "conversation_id": f"fake-conv-{idx}",
        "status": "SUCCESS",
        "response": "测试响应\n\n## 与方案不一致之处\n无\n",
    }
    sys.stdout.write(json.dumps(envelope, ensure_ascii=False) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
