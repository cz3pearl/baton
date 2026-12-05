package me.mzj.baton.requirement;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

public enum RequirementSource {
    AI_CHAT,
    WEB_UI,
    API;

    @JsonValue
    public String value() {
        return name();
    }

    @JsonCreator
    public static RequirementSource fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Requirement source must not be blank");
        }
        String normalized = raw.trim().replace('-', '_');
        return Arrays.stream(values())
                .filter(s -> s.name().equalsIgnoreCase(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported requirement source: " + raw));
    }
}
