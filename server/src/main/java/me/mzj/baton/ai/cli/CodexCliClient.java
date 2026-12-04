package me.mzj.baton.ai.cli;

import java.util.ArrayList;
import java.util.List;
import me.mzj.baton.ai.AiClient;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;

public class CodexCliClient implements AiClient {

    private final CliProviderProperties properties;
    private final CliExecutor cliExecutor;

    public CodexCliClient(CliProviderProperties properties, CliExecutor cliExecutor) {
        this.properties = properties;
        this.cliExecutor = cliExecutor;
    }

    @Override
    public AiProvider provider() {
        return AiProvider.CODEX_CLI;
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
        String executable = CliExecutor.resolveCommand(properties.getCommand(), "codex");
        String effectiveModel = (model != null && !model.isBlank()) ? model.trim() : defaultModel();
        CliExecutor.validateOptionalModelFlagValue(effectiveModel);

        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        cmd.add("exec");
        cmd.add("--ephemeral");
        cmd.add("--skip-git-repo-check");
        cmd.add("-s");
        cmd.add("read-only");
        if (!effectiveModel.isEmpty()) {
            cmd.add("-m");
            cmd.add(effectiveModel);
        }
        cmd.add("-");

        CliResult result = cliExecutor.execute(cmd, prompt, properties.getTimeout());
        if (result.exitCode() != 0) {
            throw new AiException("codex CLI exited with code " + result.exitCode() + ": " + result.errorDetail());
        }

        String stdout = result.stdout() != null ? result.stdout().trim() : "";
        if (stdout.isEmpty()) {
            throw new AiException("codex CLI returned empty output");
        }
        return stdout;
    }
}
