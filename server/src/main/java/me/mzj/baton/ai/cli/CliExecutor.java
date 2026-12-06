package me.mzj.baton.ai.cli;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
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
            case GEMINI_CLI -> "gemini";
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

    static Optional<Path> findExecutableOnSystem(AiProvider provider, String command) {
        if (command == null || command.isBlank()) {
            return Optional.empty();
        }
        String trimmed = command.trim();
        if (trimmed.contains("/") || trimmed.contains(File.separator)) {
            Path direct = Path.of(trimmed);
            return isRunnableFile(direct) ? Optional.of(direct.toAbsolutePath()) : Optional.empty();
        }

        String userHome = System.getProperty("user.home", "");
        if (provider == AiProvider.AGY_CLI && "agy".equals(trimmed) && !userHome.isBlank()) {
            Path localAgy = Path.of(userHome, ".gemini", "bin", "agy");
            if (isRunnableFile(localAgy)) {
                return Optional.of(localAgy.toAbsolutePath());
            }
        }

        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String dir : pathEnv.split(Pattern.quote(File.pathSeparator))) {
                if (dir == null || dir.isBlank()) {
                    continue;
                }
                Path candidate = Path.of(dir, trimmed);
                if (isRunnableFile(candidate)) {
                    return Optional.of(candidate.toAbsolutePath());
                }
            }
        }

        for (Path fallbackDir : standardCliDirectories(userHome)) {
            Path candidate = fallbackDir.resolve(trimmed);
            if (isRunnableFile(candidate)) {
                return Optional.of(candidate.toAbsolutePath());
            }
        }
        return Optional.empty();
    }

    private static List<Path> standardCliDirectories(String userHome) {
        List<Path> dirs = new ArrayList<>();
        dirs.add(Path.of("/opt/homebrew/bin"));
        dirs.add(Path.of("/usr/local/bin"));
        if (userHome != null && !userHome.isBlank()) {
            dirs.add(Path.of(userHome, ".local", "bin"));
            dirs.add(Path.of(userHome, ".npm-global", "bin"));
            dirs.add(Path.of(userHome, "Library", "pnpm"));
            dirs.add(Path.of(userHome, ".bun", "bin"));
            dirs.add(Path.of(userHome, ".volta", "bin"));

            Path nvmVersions = Path.of(userHome, ".nvm", "versions", "node");
            if (Files.isDirectory(nvmVersions)) {
                try (Stream<Path> children = Files.list(nvmVersions)) {
                    children.filter(Files::isDirectory)
                            .sorted(Comparator.comparing(p -> p.getFileName().toString(), Comparator.reverseOrder()))
                            .map(v -> v.resolve("bin"))
                            .forEach(dirs::add);
                } catch (IOException ignored) {
                    // Ignore unreadable nvm directory
                }
            }
        }
        return dirs;
    }

    private static boolean isRunnableFile(Path path) {
        return path != null && Files.isRegularFile(path) && Files.isExecutable(path);
    }

    CliResult execute(List<String> command, String stdinInput, Duration timeout);
}
