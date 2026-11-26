# Baton 架构与设计全景指南

> **阅读导览**：本设计文档遵循 **“由大到小、由外及内（Top-Down）”** 的结构组织——先明确 **Baton 的核心定位与设计哲学**，再划清 **全局分层与 AI 能力抽象边界**，最后深入到 **状态机契约、各包内部实现与全链路动态时序**。

---

## 目录（由大到小阅读路径）

1. **本文档（Level 0 ~ Level 1：全局视野与架构总览）** —— 核心痛点、四大设计支柱、系统上下文与模块边界红线
2. **[01-领域模型与人机协作状态机](./01-domain-and-state-machine.md)（Level 2：核心业务控制流）** —— 厂商中立的实体关系、完整状态跃迁规则、统一产物交接协议
3. **[02-模块边界与内部实现拆解](./02-module-boundaries-and-internals.md)（Level 3：模块契约与防腐隔离）** —— 单向依赖金字塔、`AiCapabilityProvider` 插件防腐层、并发与崩溃一致性设计
4. **[03-全链路时序推演与演进指南](./03-end-to-end-walkthrough-and-evolution.md)（Level 4：动态运行视角与扩展性）** —— 端到端协作调用链、核心工程取舍（Trade-offs）以及零侵入接入新 AI 能力指南

---

## 1. 背景：Baton 解决什么问题？

直接与某一个大模型聊天框或单个本地 AI 工具对话，在面对多步骤、跨领域的复杂任务时通常会遇到四个痛点：

1. **过程缺门禁（失控风险）**：AI 理解存在偏差时可能直接顺着错误假设改完大量文件，人类只能在事后回滚，缺乏“先调研对齐方案 -> 人类审批放行 -> 再动手执行”的确定性控制流。
2. **注意力被绑架（同步干等）**：并行推进多个任务时，人不得不来回切窗口盯进度，缺少把“真正需要人拍板的事项”集中推送过来的收件箱（Human Inbox）。
3. **上下文污染（Context Bloat）**：把早期探索、反复讨论、试错日志全部堆进同一个长对话，越往后模型注意力越发散、Token 成本越高。
4. **AI 工具与模型锁定（Vendor Lock-in）**：今天用本地 Antigravity 或 Claude Code，明天想换 DeepSeek / OpenAI API 或本地 Ollama，如果编排流与某一家模型/工具强绑定，每次切换都要推倒重来。

**Baton（指挥棒 / 接力棒）** 的定位正是处于 **“你（人类决策者）”** 与 **“底层多样化 AI 算力（执行者）”** 之间的**厂商中立编排服务**：
- **对上（面向人）**：提供统一的任务状态机、人工待办收件箱（Inbox Gate）与方案审阅台。
- **对下（面向 AI 生态）**：将 AI 能力彻底抽象为可热插拔的 `AiCapabilityProvider`——无论是某款云端大模型、本地开源模型，还是任意本地 Coding Agent（包括但绝不限于 Antigravity / Gemini / Claude / OpenAI），都只是受指挥棒调度的一个执行器插件。

---

## 2. 四大核心设计支柱

### 支柱一：确定性状态机 + 局部自治执行
Baton 核心引擎本身不内置任何特定模型的推理逻辑，而是将 **“宏观确定性控制”** 与 **“微观 AI 自主性”** 结合：
- **宏观流转由代码硬控**：`规划 -> 澄清/审批 -> 打回修订 -> 执行 -> 归档` 的每一步跃迁规则由 `OrchestrationEngine` 严格校验，不可越权跳步。
- **微观任务由 AI 自主完成**：在单个执行回合（Turn）内，底层 AI 提供方自主运用其推理或本地工具能力产出阶段成果。

### 支柱二：AI 能力中立与防腐层隔离（Vendor-Neutral AI Abstraction）
**核心架构铁律**：Baton 的领域模型（`model`）、持久化层（`store`）、编排引擎（`engine`）、HTTP 服务（`http`）乃至前端界面（`index.html`）**对任何具体 AI 品牌完全零感知**。
- 模型选择采用中立能力档位（`fast` / `balanced` / `deep`，亦支持透传具体模型名），由各适配器自行映射（如映射为 `gpt-4o-mini`、`deepseek-chat` 或 `flash/pro`）。
- 各提供方的专有连接参数、鉴权头、环境变量全部封闭在各自的 `provider` 插件类内部，通过自描述元数据 `ConfigField` 动态暴露给界面。

### 支柱三：产物中心化交接（Artifact-Centric Handoff）
不同阶段甚至**不同 AI 提供方之间**（例如：用擅长推理的云端 API 做规划生成 `plan.md`，审批通过后切换给本地 CLI Agent 去做代码落地执行！），均不传递杂乱的聊天历史，而是传递标准化的本地文件产物（`plan.md`、`humanNotes`、`deliverable.md`、`*_result.json`）。

### 支柱四：人在回路一等公民（Human-in-the-Loop Gate）
“挂起等待人类决策”是状态机中的一等公民节点（`InboxGate`），原生支持 **AI 主动反向提问（`CLARIFICATION`）** 与 **人类门禁审批/打回重跑（`PLAN_APPROVAL` + `REVISE`）**。

---

## 3. 全局架构总图（由外向内）

### 3.1 系统上下文视图

```mermaid
flowchart LR
    User["用户 (Web 控制台 / REST API / 外部系统)"]
    Baton["Baton 编排核心服务 (Java 21 厂商中立内核)"]
    Disk[("本地状态与产物库 data/tasks/")]

    subgraph Providers["可插拔 AI 能力生态 (AiCapabilityProvider 插件群)"]
        OAI["OpenAI 兼容 API (OpenAI / DeepSeek / Qwen / Ollama)"]
        CLI["本地 CLI Agent (Claude Code / Codex / Aider / 脚本)"]
        AGY["本地桌面/SDK 运行时 (如 Antigravity LS / SDK)"]
        Custom["未来任意扩展 Provider (MCP / Anthropic / 自研服务)"]
    end

    User -- "1. 提交目标 / 回复澄清 / 审批或打回" --> Baton
    Baton -- "2. 聚合待拍板 Inbox 与审计流" --> User
    Baton -- "3. 原子持久化任务与交接产物" --> Disk
    Baton -- "4. 统一 TurnRequest 契约调度" --> Providers
    Providers -- "5. 写回标准 JSON 回执与 Markdown 产物" --> Disk
```

### 3.2 内部五层架构与包边界全景

Baton 内部划分为 **5 个层次分明的功能域**（外加唯一组装根 `BatonApp`），所有依赖箭头**严格自上而下单向流动，核心层与具体 AI 插件彻底解耦**：

```mermaid
flowchart TD
    Root["唯一组装根 (me.mzj.baton.BatonApp) — 注册启用的 Provider 插件"]

    subgraph HTTP["1. 接入与表现层 (me.mzj.baton.http + static/index.html)"]
        Server["BatonHttpServer (中立 REST API + 动态配置接口)"]
        UI["index.html (根据 configSchema 动态渲染任意 Provider 表单)"]
    end

    subgraph Engine["2. 核心编排层 (me.mzj.baton.engine)"]
        Orch["OrchestrationEngine (人机状态机 + 虚拟线程推进 + 交接协议编译)"]
    end

    subgraph AILayer["3. AI 能力抽象与插件层 (me.mzj.baton.ai)"]
        SPI["AiCapabilityProvider (纯中立 SPI 接口) + AiProviderRegistry (开闭原则注册表)"]
        subgraph Plugins["具体适配器子包 (me.mzj.baton.ai.provider.*)"]
            P1["OpenAiCompatibleProvider"]
            P2["CliAgentProvider"]
            P3["AntigravityLsProvider / SdkProvider"]
            P4["SimulatedProvider"]
        end
    end

    subgraph Store["4. 持久化与产物层 (me.mzj.baton.store)"]
        TaskStore["FileTaskStore (内存缓存 + 原子文件落盘 + 产物读写)"]
    end

    subgraph Core["5. 领域模型与基础工具层 (me.mzj.baton.model & util)"]
        Models["Models (中立任务模型 + 自动脱敏配置容器)"]
        JsonUtil["Json (零依赖递归下降 JSON 引擎)"]
    end

    Root --> Server
    Root --> Orch
    Root --> SPI
    Root --> Plugins

    UI -- "HTTP JSON" --> Server
    Server --> Orch
    Server --> SPI
    Server --> TaskStore

    Orch -- "仅依赖抽象 SPI" --> SPI
    Orch --> TaskStore
    Plugins -. "实现 SPI" .-> SPI
    SPI --> TaskStore

    Plugins --> Core
    TaskStore --> Core
    Orch --> Core
```

---

## 4. 模块边界红线矩阵

| 模块包 | 核心职责（只负责什么） | 边界红线（严禁越界做什么） |
| :--- | :--- | :--- |
| **`me.mzj.baton.http`** | 解析 HTTP 请求、调用引擎与注册表、向前端暴露 Provider 自描述 Schema | **严禁**硬编码任何特定 AI 提供方的路由或测试逻辑；**严禁**绕过引擎直接改任务状态 |
| **`me.mzj.baton.engine`** | 驱动任务阶段跃迁、维护人工门禁不变量、组装标准产物交接指令、异步轮询结果 | **严禁**导入 `ai.provider.*` 下的任何具体实现类；**严禁**假设底层是某种特定模型或工具 |
| **`me.mzj.baton.ai` (SPI)** | 定义统一的回合调度契约（`TurnRequest` / `PollStatus` / `ConfigField`）与动态注册表 | **严禁**在接口定义中混入特定厂商字段（如 `lsAddress`、`openaiKey` 等） |
| **`me.mzj.baton.ai.provider`** | 将各自外部 AI 协议翻译为 Baton 的标准回合生命周期与产物文件落盘 | 各 Provider 之间**完全隔离、互不依赖**；**严禁**直接篡改 `WorkflowTask` 状态机 |
| **`me.mzj.baton.store`** | 提供 `task.json` 与 `runtime_config.json` 的原子落盘及 `artifacts/` 读写 | **严禁**读取任何厂商专属环境变量，**严禁**明文落盘含 `key`/`token`/`secret` 的敏感配置 |
| **`me.mzj.baton.model` & `util`** | 定义纯数据结构与通用 JSON 解析/序列化算法 | 处于依赖金字塔最底层，**严禁**反向依赖任何上层业务包 |

---

## 下一步深入阅读

- 继续了解厂商中立的领域模型、状态跃迁规则，以及 Baton 如何让“纯文本大模型 API”与“本地工具型 Agent”无缝共用同一套产物交接协议 👉 **[01-领域模型与人机协作状态机](./01-domain-and-state-machine.md)**。
