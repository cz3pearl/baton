package me.mzj.baton.ai.cli;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import me.mzj.baton.ai.AiProvider;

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

    static String expectedCliBinaryName(AiProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("CLI provider must not be null");
        }
        return switch (provider) {
            case AGY_CLI -> "agy";
            case CLAUDE_CLI -> "claude";
            case CODEX_CLI -> "codex";
            default -> throw new IllegalArgumentException("Unsupported CLI provider: " + provider);
        };
    }

    static String validateCliCommandPath(AiProvider provider, String commandPath) {
        String expectedBinary = expectedCliBinaryName(provider);
        if (commandPath == null || commandPath.isBlank()) {
            throw new IllegalArgumentException("CLI 命令路径不能为空");
        }
        String trimmed = commandPath.trim();
        if (trimmed.startsWith("-")) {
            throw new IllegalArgumentException("非法的 CLI 命令路径: " + trimmed);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c < 32 || c == 127
                    || c == ';' || c == '|' || c == '&' || c == '`' || c == '$' || c == '>' || c == '<') {
                throw new IllegalArgumentException("CLI 命令路径包含非法字符");
            }
        }
        if (expectedBinary.equals(trimmed)) {
            return trimmed;
        }

        final Path path;
        try {
            path = Path.of(trimmed);
        } catch (InvalidPathException ex) {
            throw new IllegalArgumentException("非法的 CLI 命令路径: " + trimmed, ex);
        }
        if (!path.isAbsolute() || !path.normalize().equals(path)) {
            throw new IllegalArgumentException(
                    "非法的 CLI 命令路径: 仅允许默认命令 '" + expectedBinary + "' 或不含 '..' 的规范绝对路径");
        }
        Path fileName = path.getFileName();
        if (fileName == null || !expectedBinary.equals(fileName.toString())) {
            throw new IllegalArgumentException(
                    "非法的 CLI 命令路径: 可执行文件名必须为 '" + expectedBinary + "'");
        }
        return trimmed;
    }

    CliResult execute(List<String> command, String stdinInput, Duration timeout);
}
