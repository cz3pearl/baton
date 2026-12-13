package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;

/**
 * 结果与期望一致之后的“后状态核对”挂钩（如类型库操作：按操作前状态与返回结果机械构造期望后状态，再与实际后状态整体比较）。
 * 能力在运行中经 {@link CallContext#attach(String, JsonNode)} 挂上操作前后的状态，运行器在结果比对通过后调用本接口。
 * mvn test 与验证台共用同一路径。
 */
@FunctionalInterface
public interface PostStateVerifier {

    /**
     * @param input          用例输入
     * @param actualResponse 能力的实际返回
     * @param attachments    本次运行中能力挂上的附件
     * @return 不一致时返回说明，一致时为空
     */
    Optional<PostStateMismatch> verify(JsonNode input, JsonNode actualResponse, Map<String, JsonNode> attachments);

    /**
     * @param summary         失败原因（简短）
     * @param expectedDisplay 期望后状态的展示文本
     * @param actualDisplay   实际后状态的展示文本
     */
    record PostStateMismatch(String summary, String expectedDisplay, String actualDisplay) {
    }
}
