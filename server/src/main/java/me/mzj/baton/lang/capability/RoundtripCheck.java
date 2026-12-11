package me.mzj.baton.lang.capability;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 能力的正例往返检查：从原始输入提取源文本，并由 ok 结果重新生成规范字符串以逐字比对。
 */
public record RoundtripCheck(
        Function<JsonNode, String> sourceExtractor,
        BiFunction<JsonNode, JsonNode, String> regenerator
) {
    public RoundtripCheck {
        Objects.requireNonNull(sourceExtractor, "sourceExtractor");
        Objects.requireNonNull(regenerator, "regenerator");
    }
}
