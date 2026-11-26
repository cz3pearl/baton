# 02 · 模块边界与内部实现拆解

> **上一篇**：[01 · 领域模型与人机协作状态机](./01-domain-and-state-machine.md) ｜ **下一篇**：[03 · 全链路时序推演与演进指南](./03-end-to-end-walkthrough-and-evolution.md)

本文档从代码工程实现角度拆解 `me.mzj.baton` 的模块组织，重点剖析 **AI 能力防腐层（Anti-Corruption Layer）** 如何将特定模型与工具细节彻底隔离在核心系统之外。

---

## 1. 严格单向无环的包依赖金字塔

```text
                    [ BatonApp ]                     (唯一组装根：实例化并注册 Provider 插件)
                         │
          ┌──────────────┼──────────────┐
          ▼              ▼              ▼
  [ baton.http ]  [ baton.engine ]  [ baton.ai.provider.* ] (具体提供方实现插件包)
          │              │              │
          └──────┬───────┴──────────────┘
                 ▼
           [ baton.ai ]                              (纯抽象 SPI 接口 + 注册表)
                 │
                 ▼
          [ baton.store ]                            (持久化仓库：原子状态与产物读写)
                 │
                 ▼
          [ baton.model ]                            (中立领域模型与脱敏配置结构)
                 │
                 ▼
           [ baton.util ]                            (零依赖 JSON 解析与序列化器)
```

**编译期架构保证**：
- 只有最顶层的组装入口 `BatonApp.createDefaultRegistry(...)` 引用了 `me.mzj.baton.ai.provider.*` 中的具体类。
- 如果你把 `ai/provider/AntigravityLsProvider.java` 或 `OpenAiCompatibleProvider.java` 直接删除，只需在 `BatonApp` 删掉一行 `.register(...)`，其余所有核心包（`engine`、`http`、`store`、`model`）**无需改动半个字符即可编译通过**。

---

## 2. 核心模块深度剖析

### 2.1 AI 能力抽象与插件层（`me.mzj.baton.ai` & `ai.provider`）

这是实现“不局限于任何单一 AI”的核心机制，由 **1 个 SPI 接口 + 1 个动态注册表 + N 个隔离插件** 组成：

#### (1) `AiCapabilityProvider` 统一契约
每个接入 Baton 的 AI 能力提供方只需回答三个问题：
1. **我是谁、需要什么配置？** —— `id()`、`displayName()`、`kind()`（`LLM_API` / `CLI_AGENT` / `LOCAL_RUNTIME` / `SIMULATOR`）以及 `List<ConfigField> configSchema()`。
   - **自描述动态表单**：因为 Provider 自己通过 `ConfigField(key, label, placeholder, secret)` 声明所需参数，`BatonHttpServer` 和前端 `index.html` 完全不需要写死任何厂商专属输入框，新增一个 Provider 前端自动生成对应的配置界面！
2. **我现在能用吗？** —— `isReady()`（轻量本地检查，供 `auto` 模式毫秒级探测）与 `ping()`（主动网络/进程连通性自检）。
3. **如何发起与监控一轮任务？** —— `startTurn(TurnRequest)` 与 `checkTurn(sessionId, expectedResultFile)`。

#### (2) `AiProviderRegistry` 开闭原则注册表
- 按注册先后顺序维护有序映射 `LinkedHashMap<String, AiCapabilityProvider>`。
- 当 `activeProvider = "auto"` 时，自动遍历注册表选取第一个 `isReady() == true` 的提供方；默认注册顺序为：`openai-compatible` -> `cli-agent` -> `antigravity-ls` -> `antigravity-sdk` -> `simulated`（保底总能运行）。
- 支持运行时通过 `POST /api/runtime/config` 动态热切换激活的提供方或更新某个提供方的参数字典。

#### (3) 内置四大类生态适配器对比

| 插件类 (`ai.provider.*`) | `id` | 对接目标生态 | 内部防腐适配细节 |
| :--- | :--- | :--- | :--- |
| **`OpenAiCompatibleProvider`** | `openai-compatible` | OpenAI、DeepSeek、通义千问、Moonshot、本地 Ollama / vLLM | 在虚拟线程中调用 `/chat/completions`；本地 `localhost` 端点免强制 `apiKey`；自动解析返回 JSON（含代码围栏清理）并代写 `plan.md` / `deliverable.md` / `*_result.json` |
| **`CliAgentProvider`** | `cli-agent` | Claude Code、Codex CLI、Aider、任意本地脚本 | 通过环境变量（`$BATON_PROMPT_FILE`、`$BATON_RESULT_FILE` 等）向子进程传参，**绝不把用户输入拼接到 Shell 命令字符串中**以防命令注入；支持 `stdout` 自动兜底封装回执 |
| **`AntigravityLsProvider` / `SdkProvider`** | `antigravity-ls` / `antigravity-sdk` | 本地 Antigravity 桌面端或 Python SDK | 将 Connect HTTP+JSON 协议头、CSRF Token 与 `fast -> flash_lite` / `deep -> pro` 档位映射全部收敛在插件内部 |
| **`SimulatedProvider`** | `simulated` | 内置离线沙盒演示 | 零外部凭据模拟延迟、澄清提问与方案修订，确保开箱即用与确定性单测 |

---

### 2.2 核心编排引擎层（`me.mzj.baton.engine.OrchestrationEngine`）

- **依赖反转**：引擎构造函数仅接收 `Supplier<AiCapabilityProvider>`，在每次启动规划回合（`runPlanningTurn`）或执行回合（`runExecutionTurn`）时动态获取当前激活的 Provider。
- **并发安全模型（“锁内改状态，锁外慢 I/O”）**：
  - 使用 JDK 21 虚拟线程池 `Executors.newVirtualThreadPerTaskExecutor()` 承载所有后台回合推进与周期轮询；
  - 凡涉及 `WorkflowTask` 状态读写与 `store.save(task)` 均在 `synchronized (this)` 短临界区内完成；
  - 耗时的 `provider.startTurn(...)` 与长达数分钟的 `awaitTurnResult(...)` 轮询全部位于同步块之外，保证高并发下既无状态覆盖竞态，又绝不阻塞新任务提交与人工审批响应。

---

### 2.3 持久化仓库层（`me.mzj.baton.store.FileTaskStore`）

- **纯粹性**：彻底移除了任何特定 AI 的环境变量读取逻辑，只做纯粹的 JSON 快照与 `artifacts/` 文件管理。
- **崩溃一致性（Crash-Safe Atomic Write）**：采用 `task.json.tmp` 临时文件写入 + `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)` 原子替换，即使机器断电也不会产生半截损坏的任务文件，服务重启后 `reloadAll()` 自动恢复全部任务与挂起中的人工门禁。

---

### 2.4 接入层与零依赖底座（`http` & `util`）

- **`BatonHttpServer`**：提供完全通用的 `/api/runtime/config` 与 `/api/runtime/ping?providerId=<id>` 接口，将连通性探测直接委托给 `registry.pingProvider(providerId)`。
- **`Json`**：约 330 行手写递归下降 JSON 编解码器，无任何第三方字节码或反射依赖，保证项目在任意纯 JDK 21 环境下毫秒级启动。

---

## 下一步深入阅读

接下来通过端到端动态时序图观察各层如何协同运转，并了解如何在 50 行代码内接入你自己定制的新 AI 能力 👉 **[03-全链路时序推演与演进指南](./03-end-to-end-walkthrough-and-evolution.md)**。
