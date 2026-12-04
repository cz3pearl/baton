package me.mzj.baton.ai.cli;

import java.time.Duration;
import java.util.List;

public interface CliExecutor {

    record CliResult(int exitCode, String stdout, String stderr) {
        public String errorDetail() {
            String err = stderr != null ? stderr.trim() : "";
            if (!err.isEmpty()) {
                return err;
            }
            String out = stdout != null ? stdout.trim() : "";
            return out.isEmpty() ? "(no output)" : out;
        }
    }

    static String resolveCommand(String configured, String fallback) {
        return (configured != null && !configured.isBlank()) ? configured.trim() : fallback;
    }

    static void validateOptionalModelFlagValue(String model) {
        if (model != null && model.startsWith("-")) {
            throw new IllegalArgumentException("Invalid model identifier: " + model);
        }
    }

    CliResult execute(List<String> command, String stdinInput, Duration timeout);
}
