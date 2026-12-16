#!/usr/bin/env python3
import hashlib
import json
import os
import sys

STATE_PATH = os.environ.get("BATON_REQ_HOOK_STATE_PATH") or "/tmp/baton-req-hook-state.json"
MAX_TRACKED_CONVERSATIONS = 100


def load_state():
    if not os.path.exists(STATE_PATH):
        return {}
    try:
        with open(STATE_PATH, "r", encoding="utf-8") as f:
            data = json.load(f)
            return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_state(state):
    try:
        if len(state) > MAX_TRACKED_CONVERSATIONS:
            keys = list(state.keys())[-MAX_TRACKED_CONVERSATIONS:]
            state = {k: state[k] for k in keys}
        tmp_path = STATE_PATH + ".tmp"
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(state, f)
        os.replace(tmp_path, STATE_PATH)
    except Exception:
        pass


def main():
    try:
        if os.environ.get("BATON_AUTO_PIPELINE") == "1":
            print("{}")
            return

        raw = sys.stdin.read()
        payload = json.loads(raw) if raw.strip() else {}
        conv_id = str(payload.get("conversationId") or "").strip()
        user_input = str(payload.get("lastUserInput") or "").strip()

        if not conv_id or not user_input:
            print("{}")
            return

        digest = hashlib.sha256(user_input.encode("utf-8")).hexdigest()
        state = load_state()
        if state.get(conv_id) == digest:
            print("{}")
            return

        state[conv_id] = digest
        save_state(state)

        msg = (
            f"[Baton 需求登记提醒] 收到用户新消息 (conversationId={conv_id})。"
            "请按 AGENTS.md 第 3 节执行闭环："
            "1) 若为新需求或独立诉求，先运行 `python3 scripts/req-cli.py create` 原样固化用户的原始需求描述；"
            "2) 若为对已有需求单的澄清回答或方案确认，运行 `python3 scripts/req-cli.py update --code <REQ-...>` 更新同一单的 clarified_spec 与状态，切勿把确认回复重复建单；"
            "3) 完成 git commit 后回写 delivery_note 并置为 COMPLETED。"
        )
        print(json.dumps({
            "injectSteps": [
                {"systemMessage": {"systemMessage": msg}}
            ]
        }, ensure_ascii=False))
    except Exception:
        print("{}")


if __name__ == "__main__":
    main()
