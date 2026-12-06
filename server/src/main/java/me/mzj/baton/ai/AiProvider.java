package me.mzj.baton.ai;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

public enum AiProvider {
    AGY_CLI("agy-cli"),
    GEMINI_CLI("gemini-cli"),
    OPENAI("openai"),
    ANTHROPIC("anthropic"),
    GEMINI("gemini"),
    CLAUDE_CLI("claude-cli"),
    CODEX_CLI("codex-cli");

    private final String code;

    AiProvider(String code) {
        this.code = code;
    }

    @JsonValue
    public String code() {
        return code;
    }

    @JsonCreator
    public static AiProvider fromValue(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("AI provider must not be blank");
        }
        String normalized = value.trim();
        return Arrays.stream(values())
                .filter(p -> p.code.equalsIgnoreCase(normalized) || p.name().equalsIgnoreCase(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported AI provider: " + value));
    }
}
