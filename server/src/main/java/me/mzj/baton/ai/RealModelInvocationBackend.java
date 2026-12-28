package me.mzj.baton.ai;

import java.util.Objects;
import java.util.function.BiFunction;
import me.mzj.baton.lang.ai.AiInvocationBackend;
import me.mzj.baton.lang.ai.PromptTemplateLoader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 应用层真实大模型调用后端适配器（计划 5.2，{@code docs/milestones/stage-4.md} §4.4.2）：
 * <ul>
 *   <li>位于应用层 {@code me.mzj.baton.ai} 包，单向依赖纯内核 {@code me.mzj.baton.lang.ai} 接口与提示词模板加载器，
 *       保持 {@code me.mzj.baton.lang.*} 零 Spring / 应用层反向依赖；</li>
 *   <li>通过 {@link PromptTemplateLoader#renderPrompt} 将规范化固定输入渲染进类路径提示词模板，
 *       再委托 {@link AiService#invokeInstanceRawForFramework} 调用目标模型实例；</li>
 *   <li>全程仅由框架层 {@code AiRuntimeService} 在同一事务连接上写入唯一一条带 {@code call_kind}、{@code fingerprint} 等元数据的
 *       {@code ai_call_log}，避免重复写入 {@code call_kind IS NULL} 的直调日志。</li>
 * </ul>
 */
@Component
public class RealModelInvocationBackend implements AiInvocationBackend {

    private final BiFunction<String, String, String> rawModelCaller;

    @Autowired
    public RealModelInvocationBackend(AiService aiService) {
        this(Objects.requireNonNull(aiService, "aiService")::invokeInstanceRawForFramework);
    }

    RealModelInvocationBackend(BiFunction<String, String, String> rawModelCaller) {
        this.rawModelCaller = Objects.requireNonNull(rawModelCaller, "rawModelCaller");
    }

    @Override
    public BackendReply invoke(AiInvocationContext context) {
        Objects.requireNonNull(context, "context");
        String renderedPrompt = PromptTemplateLoader.renderPrompt(
                context.callKind(),
                context.promptVersion(),
                context.canonicalInput()
        );
        try {
            String reply = rawModelCaller.apply(context.modelInstance(), renderedPrompt);
            if (reply == null) {
                return new BackendReply.InvocationFailure(
                        "模型实例 [" + context.modelInstance() + "] 返回了空响应 (null)"
                );
            }
            return new BackendReply.ReplyText(reply);
        } catch (AiException ex) {
            return new BackendReply.InvocationFailure(extractNonEmptyErrorMessage(ex));
        } catch (RuntimeException ex) {
            return new BackendReply.InvocationFailure(extractNonEmptyErrorMessage(ex));
        }
    }

    private static String extractNonEmptyErrorMessage(RuntimeException ex) {
        String message = ex.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        Throwable cause = ex.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            return ex.getClass().getSimpleName() + ": " + cause.getMessage();
        }
        return ex.getClass().getName();
    }
}
