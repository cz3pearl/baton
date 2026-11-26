# Baton — 厂商中立的本地人机协作编排服务

**Baton（指挥棒 / 接力棒）** 是一个基于 **Java 21（Virtual Threads + HttpServer + HttpClient，零第三方运行时依赖）** 实现的人机协作编排服务。

Baton 将 **“编排控制流”** 与 **“底层 AI 能力”** 彻底解耦：核心状态机不绑定任何特定模型或 Agent 平台，底层可通过统一的 `AiCapabilityProvider` SPI 自由切换 OpenAI / DeepSeek / Qwen / Ollama 兼容接口、Claude Code / Codex / Aider 等命令行 Agent，或本地 Antigravity 运行时。

## 交互与分层模型

```text
[ 你 (Baton Web 控制台 / REST API) ]
           │  1. 提交目标 / 回答澄清 / 审批或打回方案
           ▼
[ Baton 编排核心 (OrchestrationEngine + FileTaskStore) ]  <-- 100% 厂商中立
           │  2. 统一 SPI 契约 (AiCapabilityProvider + 结构化产物交接)
           ▼
[ 可插拔 AI 能力提供方插件 (me.mzj.baton.ai.provider.*) ]
   ├─ openai-compatible : 对接 OpenAI / DeepSeek / Qwen / Moonshot / 本地 Ollama / vLLM
   ├─ cli-agent         : 对接任意本地命令行 Agent (Claude Code / Codex / Aider / 自定义脚本)
   ├─ antigravity-ls    : 对接本地 Antigravity 桌面端 ConversationService
   ├─ antigravity-sdk   : 对接本地 google-antigravity Python SDK
   └─ simulated         : 开箱即用的离线沙盒模拟器（支持完整澄清/审批/修订/执行闭环）
```

## 架构与设计文档

完整的设计理念、人机协作状态机、AI 能力抽象防火墙与全链路时序推演位于 [`design/`](./design/README.md) 目录（按“由大到小、由外向内”组织）：

- [00 · 架构与设计全景指南](./design/README.md) —— 为什么需要 Baton、四大设计支柱、系统分层与模块边界红线
- [01 · 领域模型与人机协作状态机](./design/01-domain-and-state-machine.md) —— 中立实体模型、状态跃迁规则与双形态产物交接协议
- [02 · 模块边界与内部实现拆解](./design/02-module-boundaries-and-internals.md) —— 单向依赖拓扑、AI 提供方防腐层隔离与并发安全实现
- [03 · 全链路时序推演与演进指南](./design/03-end-to-end-walkthrough-and-evolution.md) —— 端到端交互时序图、工程取舍（Trade-offs）与扩展新 AI 能力指南

## 快速启动

```bash
cd /Users/miao/Work/me/baton

# 1. 运行全套自动化集成测试
./test.sh

# 2. 启动 Baton 编排服务（默认监听 http://127.0.0.1:8088）
./run.sh
```

浏览器打开 `http://127.0.0.1:8088` 即可在右上角 **“AI 能力提供方设置”** 中动态选择并配置任意 AI 提供方（配置表单会根据所选 Provider 的 `configSchema` 自动渲染）。

## 核心 REST API

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| `GET` | `/api/health` | 服务健康状态、已注册 AI 提供方列表与激活状态 |
| `POST` | `/api/runtime/config` | 热切换 `activeProvider` 或更新指定 `providerId` 的参数字典 |
| `GET` | `/api/runtime/ping?providerId=...` | 测试指定 AI 提供方的连通性或本地环境就绪状态 |
| `GET` | `/api/tasks` | 获取全部任务列表与待人工处理计数 (`pendingHumanCount`) |
| `POST` | `/api/tasks` | 创建新任务 (`title`, `goal`, `mode`, `model`, `workspacePath`) |
| `GET` | `/api/tasks/{id}` | 查询单个任务的状态、方案、交付物与审计事件流 |
| `POST` | `/api/tasks/{id}/decision` | 提交人工决策 (`APPROVE` / `REVISE` / `ANSWER` / `CANCEL` + `comment`) |
| `POST` | `/api/tasks/{id}/agent-callback` | 供外部 Agent 或 Webhook 主动回调推送步骤结果 |
