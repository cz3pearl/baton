# 01 · 领域模型与人机协作状态机

> **上一篇**：[架构与设计全景指南](./README.md) ｜ **下一篇**：[02 · 模块边界与内部实现拆解](./02-module-boundaries-and-internals.md)

本文档聚焦 Baton 的**核心业务语义层**：在彻底剥离特定 AI 厂商概念后，协作任务的数据模型如何设计？状态机如何运转？“纯大模型 API”与“本地 Agent”又如何通过统一的产物协议与引擎交接？

---

## 1. 厂商中立的领域模型（`me.mzj.baton.model.Models`）

### 1.1 核心实体关系图

```mermaid
classDiagram
    class WorkflowTask {
        +String id
        +String title
        +String goal
        +WorkflowMode mode
        +TaskPhase phase
        +String model
        +String workspacePath
        +String planMarkdown
        +String finalDeliverable
        +int revisionCount
        +List~String~ humanNotes
        +InboxGate activeGate
        +List~TaskStep~ steps
        +List~TaskEvent~ events
    }

    class TaskStep {
        +String id
        +String phase
        +String title
        +StepStatus status
        +String providerId
        +String providerName
        +String sessionId
        +String promptFile
        +String resultFile
        +String summary
    }

    class InboxGate {
        +String id
        +GateType type
        +String stageBeforeGate
        +String title
        +String prompt
        +List~String~ questions
        +List~String~ options
        +String artifactPreview
        +boolean resolved
        +String humanAction
        +String humanComment
    }

    class RuntimeConfig {
        +String activeProvider
        +String defaultModel
        +Map~String, Map~ providerSettings
    }

    WorkflowTask "1" *-- "0..1" InboxGate : "当前挂起门禁 (activeGate)"
    WorkflowTask "1" *-- "0..*" TaskStep : "跨提供方执行回合 (steps)"
```

### 1.2 关键抽象设计点

1. **中立的模型表达（`WorkflowTask.model`）**：
   - 默认支持三个语义化能力档位：**`fast`（轻量快速）**、**`balanced`（均衡默认）**、**`deep`（深度推理）**，同时也允许直接填入具体模型标识（如 `deepseek-reasoner`、`gpt-4.1`、`qwen-coder-plus`）。
   - 核心模型只负责原样透传该字符串，至于 `"deep"` 究竟对应某家云厂商的旗舰推理模型还是某个本地 Agent 的高级模式，完全交由当前激活的 `AiCapabilityProvider` 内部解释。
2. **跨提供方步骤追踪（`TaskStep`）**：
   - 每个 `TaskStep` 记录的是通用的 `providerId`、`providerName` 与 `sessionId`（如 `oai-xxx`、`cli-xxx`、`ls-xxx`）。
   - **混合编排潜力**：正因为每个回合独立记录 `providerId`，同一个任务完全可以在第 1 步使用云端推理 API 生成 `plan.md`，人工批准后切换为本地 `cli-agent` 在第 2 步落地修改代码，状态机衔接顺畅无阻。
3. **可扩展且自动脱敏的配置容器（`RuntimeConfig`）**：
   - 不在 `RuntimeConfig` 类上定义任何特定厂商字段，而是采用二级映射 `Map<String, Map<String, String>> providerSettings`（按 `providerId` 隔离命名空间）。
   - 内置通用脱敏规则 `isSecretKey(key)`：任何键名包含 `key`、`token`、`secret`、`password` 的配置项，在 API 返回时自动掩码为 `"***"`，在落盘 `runtime_config.json` 时自动剥离（仅驻留内存或从环境变量注入）。
4. **标准三方审计角色（`TaskEvent.actor`）**：
   - 统一抽象为三类参与者：**`USER`（人类决策者）**、**`ORCHESTRATOR`（Baton 编排服务）**、**`AI_AGENT`（底层 AI 能力提供方）**。

---

## 2. 人机协作状态机（State Machine）

Baton 提供两种任务流转模式（`WorkflowMode`）：
- **`PLAN_THEN_EXECUTE`（默认标准模式）**：AI 先调研制定方案 -> 人类审批门禁 -> 获批后执行。
- **`DIRECT_EXECUTE`（直通模式）**：跳过前置方案审批，直接进入执行阶段（执行途中遇到重大歧义仍可主动挂起请求人类澄清）。

### 2.1 状态跃迁图

```mermaid
stateDiagram-v2
    [*] --> CREATED : 用户创建任务

    CREATED --> PLANNING : 模式 = PLAN_THEN_EXECUTE
    CREATED --> EXECUTING : 模式 = DIRECT_EXECUTE

    PLANNING --> WAITING_CLARIFICATION : AI 返回 NEED_CLARIFICATION
    WAITING_CLARIFICATION --> PLANNING : 人类提交 ANSWER (恢复规划)

    PLANNING --> WAITING_PLAN_APPROVAL : AI 返回 READY_FOR_APPROVAL (产出 plan.md)

    WAITING_PLAN_APPROVAL --> PLANNING : 人类选择 REVISE (revisionCount++, 附修改意见)
    WAITING_PLAN_APPROVAL --> EXECUTING : 人类选择 APPROVE (锁定获批方案)

    EXECUTING --> WAITING_CLARIFICATION : AI 返回 NEED_CLARIFICATION
    WAITING_CLARIFICATION --> EXECUTING : 人类提交 ANSWER (恢复执行)

    EXECUTING --> COMPLETED : AI 返回 COMPLETED (产出 deliverable.md)

    PLANNING --> FAILED : 提供方调用失败或超时
    EXECUTING --> FAILED : 提供方调用失败或超时

    WAITING_PLAN_APPROVAL --> CANCELLED : 人类选择 CANCEL
    WAITING_CLARIFICATION --> CANCELLED : 人类选择 CANCEL
    PLANNING --> CANCELLED : 人类选择 CANCEL
    EXECUTING --> CANCELLED : 人类选择 CANCEL

    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

### 2.2 核心状态防护不变量

- **单活门禁约束**：只有当 `phase.needsHuman() == true` 且 `activeGate.resolved == false` 时，才接受人类的 `APPROVE` / `REVISE` / `ANSWER` 决策，其余时机一律返回 `409 Conflict`，杜绝并发重复提交。
- **有效反馈约束**：选择 `REVISE` 打回重跑时强制要求非空修改意见，并将其追加进 `task.humanNotes`，确保下一轮 AI 规划明确知晓修改方向。
- **阶段记忆恢复**：`InboxGate.stageBeforeGate` 精确记住挂起前是处于 `PLANNING` 还是 `EXECUTING`，回答完澄清问题后无缝恢复原阶段。

---

## 3. 兼容“纯模型 API”与“工具型 Agent”的统一产物交接协议

不同形态的 AI 能力有一个本质差异：
- **工具型 Agent**（如 Claude Code、Aider、Antigravity）自己拥有本地文件读写工具，可以直接把 `plan.md` 和 `*_result.json` 写进磁盘；
- **纯文本大模型 API**（如 OpenAI / DeepSeek / Ollama `/v1/chat/completions`）只能返回一段字符串响应，没有本地写文件能力。

**Baton 如何消除这一差异，让上层 `OrchestrationEngine` 用同一套逻辑处理它们？**

答案是 **“引擎只认本地产物文件，能力差异由 Provider 适配器抹平”**：

```text
data/tasks/task-8f9e1a2b/
├── task.json                         # 任务聚合根原子快照
└── artifacts/
    ├── goal.md                       # 初始用户目标
    ├── plan-1-r1_prompt.md           # 引擎生成的标准化输入指令
    ├── plan-1-r1_result.json         # 标准化 JSON 结果回执（引擎唯一读取点）
    ├── plan.md                       # 最新实施方案 Markdown
    ├── exec-2_prompt.md              # 正式执行阶段输入指令
    ├── exec-2_result.json            # 执行阶段 JSON 结果回执
    └── deliverable.md                # 最终交付报告 Markdown
```

1. **当底层是工具型 Agent 时**：Agent 直接按 Prompt 中的路径将结果写入 `*_result.json`（若某 CLI 工具只把结果打到了 `stdout`，`CliAgentProvider` 会在进程退出码为 `0` 时自动捕获 `stdout` 补写成标准 `*_result.json`）。
2. **当底层是纯文本大模型 API 时**：`OpenAiCompatibleProvider` 接收模型返回的 JSON 字符串（剥离可能存在的 Markdown 代码块围栏），自动替模型将 `planMarkdown` / `deliverableMarkdown` 和 `*_result.json` 落盘。

通过这一设计，`OrchestrationEngine` 永远只需要读取 `*_result.json` 中的统一 Schema：
- `outcome`: `"NEED_CLARIFICATION"` | `"READY_FOR_APPROVAL"` | `"COMPLETED"`
- `summary`: 一句话摘要
- `questions` / `options`: 当请求人工澄清时的结构化问题与候选项
- `planMarkdown` / `deliverableMarkdown`: 阶段核心产物正文

---

## 下一步深入阅读

接下来深入代码工程内部，查看 `AiCapabilityProvider` 插件防腐层、开闭原则注册表与五大模块的并发实现细节 👉 **[02-模块边界与内部实现拆解](./02-module-boundaries-and-internals.md)**。
