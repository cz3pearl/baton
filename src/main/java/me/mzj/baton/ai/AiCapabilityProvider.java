package me.mzj.baton.ai;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 通用 AI 能力提供方 SPI（Vendor-Neutral AI Capability Provider）。
 *
 * 核心编排引擎（OrchestrationEngine）仅依赖此抽象接口，不感知底层调用的是：
 * - 云端/本地兼容大模型 API（OpenAI / Claude / DeepSeek / Qwen / Ollama / vLLM）
 * - 本地命令行 Coding Agent（Claude Code / Codex / Aider / 自定义脚本）
 * - 本地桌面端或 SDK 运行时（如 Antigravity LS / Python SDK）
 * - 离线沙盒模拟器（SimulatedProvider）
 */
public interface AiCapabilityProvider {

    enum ProviderKind {
        LLM_API,
        CLI_AGENT,
        LOCAL_RUNTIME,
        SIMULATOR
    }

    enum RunState {
        RUNNING,
        IDLE,
        FAILED
    }

    record ConfigField(
            String key,
            String label,
            String placeholder,
            boolean secret
    ) {}

    record TurnRequest(
            String taskId,
            String stepId,
            String title,
            String phase,
            String modelProfile,
            String workspacePath,
            Path artifactsDir,
            Path promptFile,
            Path expectedResultFile,
            String promptText
    ) {}

    record DispatchHandle(
            String sessionId,
            String providerId,
            String providerName
    ) {}

    record PollStatus(
            RunState state,
            String rawState,
            String errorMessage
    ) {}

    record PingResult(
            boolean ok,
            String message
    ) {}

    /** 全局唯一标识（如 "openai-compatible", "cli-agent", "antigravity-ls", "simulated"） */
    String id();

    /** 面向界面展示的可读名称 */
    String displayName();

    /** 能力接入形态分类 */
    ProviderKind kind();

    /** 声明该提供方支持动态配置的参数元数据，供前端自动渲染配置表单 */
    default List<ConfigField> configSchema() {
        return List.of();
    }

    /** 应用来自配置中心或环境变量的键值配置 */
    default void applyConfig(Map<String, String> settings) {}

    /** 当前提供方是否具备可用凭据/本地环境（用于 auto 模式自动探测） */
    boolean isReady();

    /** 当前就绪状态说明 */
    String statusDetail();

    /** 主动连通性或环境健康检查 */
    default PingResult ping() {
        return new PingResult(isReady(), statusDetail());
    }

    /** 启动一个异步 AI 执行回合（规划或执行） */
    DispatchHandle startTurn(TurnRequest request) throws Exception;

    /** 非阻塞轮询该回合的运行状态 */
    PollStatus checkTurn(String sessionId, Path expectedResultFile) throws Exception;
}
