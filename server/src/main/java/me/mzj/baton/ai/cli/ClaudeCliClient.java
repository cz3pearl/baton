package me.mzj.baton.ai.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;

public class ClaudeCliClient implements AiClient {

    private final CliProviderProperties properties;
    private final CliExecutor cliExecutor;
    private final ObjectMapper objectMapper;

    public ClaudeCliClient(CliProviderProperties properties, CliExecutor cliExecutor, ObjectMapper objectMapper) {
        this.properties = properties;
        this.cliExecutor = cliExecutor;
        this.objectMapper = objectMapper;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.CLAUDE_CLI;
    }

    @Override
    public String defaultModel() {
        String configured = properties.getModel();
        return (configured != null && !configured.isBlank()) ? configured.trim() : "";
    }

    @Override
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String executable = CliExecutor.resolveCommand(properties.getCommand(), "claude");
        String effectiveModel = (model != null && !model.isBlank()) ? model.trim() : defaultModel();
        CliExecutor.validateOptionalModelFlagValue(effectiveModel);

        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("-p");
        cmd.add("--output-format");
        cmd.add("json");
        cmd.add("--no-session-persistence");
        cmd.add("--tools");
        cmd.add("");
        if (!effectiveModel.isEmpty()) {
            cmd.add("--model");
            cmd.add(effectiveModel);
        }
        cmd.add("--");
        cmd.add(prompt);

        CliResult result = cliExecutor.execute(cmd, null, properties.getTimeout());
        String stdout = result.stdout() != null ? result.stdout().trim() : "";

        if (!stdout.isEmpty()) {
            try {
                JsonNode root = objectMapper.readTree(stdout);
                if (root.path("is_error").asBoolean(false)) {
                    throw new AiException("claude CLI reported error: " + root.path("result").asText(stdout));
                }
                if (result.exitCode() == 0 && root.hasNonNull("result")) {
                    return root.get("result").asText();
                }
            } catch (IOException ignored) {
                // Handle exit code or plain-text fallback below.
            }
        }

        if (result.exitCode() != 0) {
            throw new AiException("claude CLI exited with code " + result.exitCode() + ": " + result.errorDetail());
        }
        if (stdout.isEmpty()) {
            throw new AiException("claude CLI returned empty output");
        }
        return stdout;
    }
}
