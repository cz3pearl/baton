package me.mzj.baton.ai.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;

/**
 * Invokes Google's standalone Gemini CLI ({@code gemini}, {@code @google/gemini-cli}) directly
 * in non-interactive headless JSON mode without going through Antigravity ({@code agy}).
 */
public class GeminiCliClient implements AiClient {

    private static final String DEFAULT_COMMAND = "gemini";

    private final CliProviderProperties properties;
    private final CliExecutor cliExecutor;
    private final ObjectMapper objectMapper;
    private final Function<String, Optional<Path>> executableLocator;

    public GeminiCliClient(CliProviderProperties properties, CliExecutor cliExecutor, ObjectMapper objectMapper) {
        this(
                properties,
                cliExecutor,
                objectMapper,
                cmd -> CliExecutor.findExecutableOnSystem(AiProvider.GEMINI_CLI, cmd)
        );
    }

    GeminiCliClient(
            CliProviderProperties properties,
            CliExecutor cliExecutor,
            ObjectMapper objectMapper,
            Function<String, Optional<Path>> executableLocator) {
        this.properties = properties;
        this.cliExecutor = cliExecutor;
        this.objectMapper = objectMapper;
        this.executableLocator = executableLocator;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.GEMINI_CLI;
    }

    @Override
    public String defaultModel() {
        String configured = properties.getModel();
        if (configured == null || configured.isBlank() || "default".equalsIgnoreCase(configured.trim())) {
            return "";
        }
        return configured.trim();
    }

    @Override
    public String resolveModel(String modelOverride) {
        if (modelOverride != null && !modelOverride.isBlank()) {
            String trimmed = modelOverride.trim();
            return "default".equalsIgnoreCase(trimmed) ? "" : trimmed;
        }
        return defaultModel();
    }

    @Override
    public String call(String prompt, String model) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Prompt must not be blank");
        }
        String executable = resolveExecutable();
        String effectiveModel = resolveModel(model);
        CliExecutor.validateOptionalModelFlagValue(effectiveModel);

        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("--prompt=" + prompt);
        if (!effectiveModel.isEmpty()) {
            cmd.add("--model=" + effectiveModel);
        }
        cmd.add("--output-format=json");

        CliResult result = cliExecutor.execute(cmd, null, properties.getTimeout());
        String stdout = result.stdout() != null ? result.stdout().trim() : "";

        JsonNode root = tryParseJsonEnvelope(stdout);
        if (root != null && root.isObject()) {
            JsonNode errorNode = root.get("error");
            if (errorNode != null && !errorNode.isNull() && (!errorNode.isBoolean() || errorNode.asBoolean())) {
                String errDetail = errorNode.isObject()
                        ? errorNode.path("message").asText(errorNode.toString())
                        : errorNode.asText();
                throw new AiException("gemini CLI reported error: " + errDetail);
            }
            if ("ERROR".equalsIgnoreCase(root.path("status").asText())
                    || root.path("is_error").asBoolean(false)) {
                throw new AiException("gemini CLI reported error: " + root.path("response").asText(stdout));
            }
            if (result.exitCode() == 0 && root.hasNonNull("response")) {
                return root.get("response").asText().strip();
            }
        }

        if (result.exitCode() != 0) {
            throw new AiException("gemini CLI exited with code " + result.exitCode() + ": " + result.errorDetail());
        }
        if (stdout.isEmpty()) {
            throw new AiException("gemini CLI returned empty output");
        }
        return stdout;
    }

    String resolveExecutable() {
        String configured = CliExecutor.resolveCommand(properties.getCommand(), DEFAULT_COMMAND);
        if (!DEFAULT_COMMAND.equals(configured)) {
            return configured;
        }
        if (executableLocator != null) {
            return executableLocator.apply(DEFAULT_COMMAND)
                    .map(p -> p.toAbsolutePath().toString())
                    .orElse(DEFAULT_COMMAND);
        }
        return DEFAULT_COMMAND;
    }

    private JsonNode tryParseJsonEnvelope(String stdout) {
        if (stdout == null || stdout.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readTree(stdout);
        } catch (IOException ignored) {
            // @google/gemini-cli may emit diagnostic lines (e.g. "Loaded cached credentials.") before the JSON block.
            int firstBrace = stdout.indexOf('{');
            int lastBrace = stdout.lastIndexOf('}');
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                try {
                    return objectMapper.readTree(stdout.substring(firstBrace, lastBrace + 1));
                } catch (IOException ignoredAgain) {
                    return null;
                }
            }
            return null;
        }
    }
}
