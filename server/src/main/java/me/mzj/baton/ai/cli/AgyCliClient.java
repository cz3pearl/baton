package me.mzj.baton.ai.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;

public class AgyCliClient implements AiClient {

    private static final String DEFAULT_COMMAND = "agy";
    private static final String DEFAULT_MODEL = "gemini-4-carbon-high";

    private static final Map<String, String> MODEL_ALIASES = Map.of(
            "gemini-4-carbon", "gemini-4-carbon-high",
            "gemini-4-neon", "gemini-4-neon-high",
            "gemini-4-hydrogen", "gemini-4-hydrogen-high"
    );

    private final CliProviderProperties properties;
    private final CliExecutor cliExecutor;
    private final ObjectMapper objectMapper;
    private final Path localDefaultBinary;

    public AgyCliClient(CliProviderProperties properties, CliExecutor cliExecutor, ObjectMapper objectMapper) {
        this(
                properties,
                cliExecutor,
                objectMapper,
                Path.of(System.getProperty("user.home", ""), ".gemini", "bin", "agy")
        );
    }

    AgyCliClient(
            CliProviderProperties properties,
            CliExecutor cliExecutor,
            ObjectMapper objectMapper,
            Path localDefaultBinary) {
        this.properties = properties;
        this.cliExecutor = cliExecutor;
        this.objectMapper = objectMapper;
        this.localDefaultBinary = localDefaultBinary;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.AGY_CLI;
    }

    @Override
    public String defaultModel() {
        String configured = properties.getModel();
        String raw = (configured != null && !configured.isBlank()) ? configured.trim() : DEFAULT_MODEL;
        return normalizeModel(raw);
    }

    @Override
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String executable = resolveExecutable();
        String effectiveModel = resolveModel(model);

        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("--prompt=" + prompt);
        cmd.add("--model=" + effectiveModel);
        cmd.add("--output-format=json");
        cmd.add("--disable-slash-commands");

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
                return root.get("response").asText().strip();
            }
        } catch (IOException ignored) {
            // Fall back to plain text if CLI returned raw text instead of a JSON envelope.
        }
        return stdout;
    }

    @Override
    public String resolveModel(String modelOverride) {
        if (modelOverride != null && !modelOverride.isBlank()) {
            return normalizeModel(modelOverride.trim());
        }
        return defaultModel();
    }

    String resolveExecutable() {
        String configured = CliExecutor.resolveCommand(properties.getCommand(), DEFAULT_COMMAND);
        if (!DEFAULT_COMMAND.equals(configured)) {
            return configured;
        }
        if (localDefaultBinary != null
                && Files.isRegularFile(localDefaultBinary)
                && Files.isExecutable(localDefaultBinary)) {
            return localDefaultBinary.toAbsolutePath().toString();
        }
        return DEFAULT_COMMAND;
    }

    static String normalizeModel(String model) {
        String alias = MODEL_ALIASES.get(model.toLowerCase(Locale.ROOT));
        return alias != null ? alias : model;
    }
}
