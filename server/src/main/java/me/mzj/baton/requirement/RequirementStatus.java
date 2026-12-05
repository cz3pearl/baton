package me.mzj.baton.requirement;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

public enum RequirementStatus {
    CAPTURED,
    IN_PROGRESS,
    COMPLETED,
    CANCELED;

    @JsonValue
    public String value() {
        return name();
    }

    @JsonCreator
    public static RequirementStatus fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Requirement status must not be blank");
        }
        String normalized = raw.trim().replace('-', '_');
        return Arrays.stream(values())
                .filter(s -> s.name().equalsIgnoreCase(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported requirement status: " + raw));
    }
}
