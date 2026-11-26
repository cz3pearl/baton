#!/usr/bin/env python3
"""
Antigravity Python SDK 本地子进程桥接脚本（供 Java PythonSdkGateway 调用）。
安装依赖：pip install google-antigravity
"""
import argparse
import asyncio
import json
import os
import sys
from pathlib import Path


async def run_agent(prompt_file: Path, result_file: Path, phase: str, workspace: str | None) -> None:
    from google.antigravity import Agent, CapabilitiesConfig, LocalAgentConfig

    if workspace and os.path.isdir(workspace):
        os.chdir(workspace)

    prompt_text = prompt_file.read_text(encoding="utf-8")
    config = LocalAgentConfig(
        system_instructions=(
            "You are collaborating with a local Java orchestration service. "
            "Follow the handoff protocol in the prompt and write the JSON result file accurately."
        ),
        capabilities=CapabilitiesConfig(),
    )

    collected_tokens: list[str] = []
    async with Agent(config) as agent:
        response = await agent.chat(prompt_text)
        async for token in response:
            sys.stdout.write(token)
            sys.stdout.flush()
            collected_tokens.append(token)
        print()

    # 兜底：若模型仅在回复中输出文本而未直接落盘 result_file，则自动封装写入
    if not result_file.is_file():
        full_text = "".join(collected_tokens).strip()
        fallback = {
            "outcome": "READY_FOR_APPROVAL" if phase == "PLANNING" else "COMPLETED",
            "summary": full_text[:160] if full_text else "Antigravity Python SDK 执行完毕",
            "planMarkdown" if phase == "PLANNING" else "deliverableMarkdown": full_text,
        }
        result_file.parent.mkdir(parents=True, exist_ok=True)
        result_file.write_text(json.dumps(fallback, ensure_ascii=False, indent=2), encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Bridge Java Orchestrator to google-antigravity SDK")
    parser.add_argument("--prompt-file", required=True)
    parser.add_argument("--result-file", required=True)
    parser.add_argument("--phase", default="EXECUTING")
    parser.add_argument("--workspace", default="")
    args = parser.parse_args()

    asyncio.run(
        run_agent(
            Path(args.prompt_file),
            Path(args.result_file),
            args.phase,
            args.workspace or None,
        )
    )


if __name__ == "__main__":
    main()
