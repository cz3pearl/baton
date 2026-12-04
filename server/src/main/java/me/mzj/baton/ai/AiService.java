package me.mzj.baton.ai;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import me.mzj.baton.ai.config.BatonAiProperties;
import org.springframework.stereotype.Service;

@Service
public class AiService {

    private final Map<AiProvider, AiClient> clients;
    private final BatonAiProperties properties;

    public AiService(List<AiClient> clientList, BatonAiProperties properties) {
        this.properties = properties;
        Map<AiProvider, AiClient> map = new EnumMap<>(AiProvider.class);
        for (AiClient client : clientList) {
            AiClient previous = map.put(client.provider(), client);
            if (previous != null) {
                throw new IllegalStateException("Duplicate AiClient registered for provider: " + client.provider());
            }
        }
        this.clients = Collections.unmodifiableMap(map);
    }

    public AiProvider defaultProvider() {
        AiProvider configured = properties.getDefaultProvider();
        return configured != null ? configured : AiProvider.AGY_CLI;
    }

    public String resolveEffectiveModel(AiProvider provider, String modelOverride) {
        if (modelOverride != null && !modelOverride.isBlank()) {
            return modelOverride.trim();
        }
        return requireClient(provider).defaultModel();
    }

    public String call(String prompt) {
        return call(defaultProvider(), null, prompt);
    }

    public String call(AiProvider provider, String prompt) {
        return call(provider, null, prompt);
    }

    public String call(AiProvider provider, String model, String prompt) {
        if (provider == null) {
            throw new IllegalArgumentException("AI provider must not be null");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        return requireClient(provider).call(prompt, model);
    }

    private AiClient requireClient(AiProvider provider) {
        AiClient client = clients.get(provider);
        if (client == null) {
            throw new AiException("No AI client registered for provider: " + provider.code());
        }
        return client;
    }
}
