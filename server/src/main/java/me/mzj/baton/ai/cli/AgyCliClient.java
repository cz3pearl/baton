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

public class AgyCliClient implements AiClient {

    private static final String DEFAULT_MODEL = "gemini-4-carbon";

    private final CliProviderProperties properties;
    private final CliExecutor cliExecutor;
    private final ObjectMapper objectMapper;

    public AgyCliClient(CliProviderProperties properties, CliExecutor cliExecutor, ObjectMapper objectMapper) {
        this.properties = properties;
        this.cliExecutor = cliExecutor;
        this.objectMapper = objectMapper;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.AGY_CLI;
    }

    @Override
    public String defaultModel() {
        String configured = properties.getModel();
        return (configured != null && !configured.isBlank()) ? configured.trim() : DEFAULT_MODEL;
    }

    @Override
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String executable = CliExecutor.resolveCommand(properties.getCommand(), "agy");
        String effectiveModel = (model != null && !model.isBlank()) ? model.trim() : defaultModel();

        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("--prompt=" + prompt);
        cmd.add("--model=" + effectiveModel);
        cmd.add("--output-format=json");

        CliResult result = cliExecutor.execute(cmd, null, properties.getTimeout());
        if (result.exitCode() != 0) {
            throw new AiException("agy CLI exited with code " + result.exitCode() + ": " + result.errorDetail());
        }

        String stdout = result.stdout() != null ? result.stdout().trim() : "";
        if (stdout.isEmpty()) {
            throw new AiException("agy CLI returned empty output");
        }

        try {
            JsonNode root = objectMapper.readTree(stdout);
            if ("ERROR".equalsIgnoreCase(root.path("status").asText())) {
                throw new AiException("agy CLI reported error: " + root.path("response").asText(stdout));
            }
            if (root.hasNonNull("response")) {
                return root.get("response").asText();
            }
        } catch (IOException ignored) {
            // Fall back to plain text if CLI returned raw text instead of a JSON envelope.
        }
        return stdout;
    }
}
