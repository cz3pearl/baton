package me.mzj.baton.ai;

public interface AiClient {

    AiProvider provider();

    String defaultModel();

    default String resolveModel(String modelOverride) {
        if (modelOverride != null && !modelOverride.isBlank()) {
            return modelOverride.trim();
        }
        return defaultModel();
    }

    default String call(String prompt) {
        return call(prompt, null);
    }

    String call(String prompt, String model);
}
