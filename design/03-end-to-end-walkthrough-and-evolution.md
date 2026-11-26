# 03 · 全链路时序推演与演进指南

> **上一篇**：[02 · 模块边界与内部实现拆解](./02-module-boundaries-and-internals.md) ｜ **返回首页**：[架构与设计全景指南](./README.md)

本文档从**动态运行视角**展示一次完整的人机协作任务如何在各模块间流转，总结关键工程权衡，并演示如何零侵入地扩展新的 AI 能力或编排模式。

---

## 1. 端到端全链路交互时序

以下时序图展示了一次典型的 **“提交任务 -> AI 规划 -> 人类打回修订 -> 人类批准（甚至在执行前热切换另一个 AI 提供方！） -> AI 落地执行”** 全过程：

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户 (Web 控制台 / API)
    participant HTTP as BatonHttpServer
    participant Engine as OrchestrationEngine
    participant Reg as AiProviderRegistry
    participant P1 as 提供方 A (如 OpenAiCompatibleProvider)
    participant P2 as 提供方 B (如 CliAgentProvider)
    participant Store as FileTaskStore

    rect rgb(30, 41, 59)
    note over User,Store: 阶段一：创建任务并由当前激活提供方生成初版方案
    User->>HTTP: POST /api/tasks (goal, mode=PLAN_THEN_EXECUTE, model=deep)
    HTTP->>Engine: createTask(req)
    Engine->>Store: 原子保存 task (CREATED) 与 goal.md
    Engine-->>HTTP: 返回 201 Created
    Engine->>Reg: resolveActiveProvider()
    Reg-->>Engine: 返回提供方 A (openai-compatible)
    Engine->>P1: startTurn(PLANNING, plan-1-r1_prompt.md)
    P1->>Store: 调用大模型接口并将返回 JSON 落盘为 plan.md + plan-1-r1_result.json
    Engine->>Store: 检测到结果文件, 挂载 InboxGate, 更新 phase=WAITING_PLAN_APPROVAL
    end

    rect rgb(55, 40, 20)
    note over User,Store: 阶段二：人在回路审阅 —— 打回修订与批准放行
    User->>HTTP: POST /api/tasks/{id}/decision (action=REVISE, comment="增加异常重试与单元测试")
    HTTP->>Engine: submitHumanDecision(...)
    Engine->>Store: revisionCount++, 追加 humanNotes
    Engine->>P1: startTurn(PLANNING, 携带旧方案与人类修订意见的新回合 plan-2-r2)
    P1->>Store: 生成新版 plan.md 与 plan-2-r2_result.json
    Engine->>Store: 更新 phase=WAITING_PLAN_APPROVAL

    opt 可选：执行阶段切换为擅长本地改代码的 CLI Agent
        User->>HTTP: POST /api/runtime/config (activeProvider="cli-agent")
        HTTP->>Reg: 热切换激活提供方为 cli-agent
    end

    User->>HTTP: POST /api/tasks/{id}/decision (action=APPROVE)
    HTTP->>Engine: submitHumanDecision(...) -> 锁定批准方案, 启动执行阶段
    end

    rect rgb(15, 50, 40)
    note over User,Store: 阶段三：交由激活提供方落地执行并归档交付物
    Engine->>Reg: resolveActiveProvider()
    Reg-->>Engine: 返回提供方 B (cli-agent)
    Engine->>P2: startTurn(EXECUTING, 携带获批 plan.md 的 exec-3_prompt.md)
    P2->>Store: 子进程执行完毕, 产出 deliverable.md 与 exec-3_result.json
    Engine->>Store: 更新 phase=COMPLETED, 记录审计事件
    User->>HTTP: GET /api/tasks/{id} -> 查阅最终交付报告与跨提供方步骤轨迹
    end
```

---

## 2. 核心工程权衡（Design Trade-offs）

### 2.1 为什么用“每回合干净上下文 + 结构化产物”替代“单一长会话”？
1. **天然支持跨 AI 提供方接力**：因为上下文保存在中立的 `plan.md` 和 `humanNotes` 中，而不是锁死在某家模型私有的 `thread_id` 或会话内存里，你可以随时在不同阶段切换最合适的模型或工具（例如：用擅长推理的云端 API 出方案，用免费的本地模型或本地 CLI Agent 做机械执行）。
2. **杜绝长上下文腐化**：每一轮修订和执行收到的都是高信噪比的最新契约，不被前几轮废弃的试错过程干扰。

### 2.2 为什么 `CliAgentProvider` 用环境变量传参而不是拼接命令行字符串？
用户输入的任务目标与方案中经常包含引号、换行、代码块甚至 `$()` 符号。若直接做字符串模板替换拼进 `/bin/sh -c` 会引发严重的命令注入与转义崩溃；而把提示词落盘并通过环境变量 `$BATON_PROMPT_FILE` 传递给子进程，既做到了 100% 注入免疫，又支持任意长度的复杂文本。

### 2.3 为什么采用 `ConfigField` 自描述元数据？
如果每增加一种 AI 提供方都要去改 `RuntimeConfig.java`、`BatonHttpServer.java` 和 `index.html` 三处代码，抽象就形同虚设。通过 `provider.configSchema()` 自描述机制，配置项的定义权回归到具体插件自身，真正做到前后端对具体 AI 品牌零耦合。

---

## 3. 扩展指南：如何在 5 分钟内接入一个新的 AI 能力？

假设你未来想接入一个全新的内部自研 AI 服务（或 Anthropic 原生 API / MCP Server），只需 **2 步**，无需触碰任何核心编排代码：

### 第 1 步：在 `me.mzj.baton.ai.provider` 下新建实现类

```java
public final class MyCustomAiProvider implements AiCapabilityProvider {
    @Override public String id() { return "my-custom-ai"; }
    @Override public String displayName() { return "公司内部自研 AI 引擎"; }
    @Override public ProviderKind kind() { return ProviderKind.LLM_API; }

    @Override
    public List<ConfigField> configSchema() {
        return List.of(
            new ConfigField("endpoint", "内部网关地址", "https://ai.internal/v1", false),
            new ConfigField("accessToken", "访问令牌", "Bearer ...", true)
        );
    }

    @Override public void applyConfig(Map<String, String> settings) { /* 保存参数 */ }
    @Override public boolean isReady() { /* 检查 endpoint 与 token 是否非空 */ }
    @Override public String statusDetail() { /* 返回状态描述 */ }
    @Override public DispatchHandle startTurn(TurnRequest req) { /* 异步调用并落盘 req.expectedResultFile() */ }
    @Override public PollStatus checkTurn(String sessionId, Path expectedResultFile) { /* 返回 RUNNING / IDLE / FAILED */ }
}
```

### 第 2 步：在 `BatonApp.createDefaultRegistry` 注册一行

```java
return new AiProviderRegistry(store)
        .register(new MyCustomAiProvider()) // <-- 仅新增这一行！
        .register(new OpenAiCompatibleProvider())
        ...
```

重启 `./run.sh` 后：
- Web 控制台的“AI 能力提供方设置”下拉框会自动出现 **“公司内部自研 AI 引擎”**；
- 选中后会自动渲染 `endpoint` 文本框与自动脱敏的 `accessToken` 密码框；
- 全套“方案规划 -> 需求澄清 -> 打回修订 -> 审批放行 -> 执行归档”能力即刻对其生效！
