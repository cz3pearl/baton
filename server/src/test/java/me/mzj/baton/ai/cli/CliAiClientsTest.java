package me.mzj.baton.ai.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import me.mzj.baton.ai.AiException;
import me.mzj.baton.ai.AiProvider;
import me.mzj.baton.ai.cli.CliExecutor.CliResult;
import me.mzj.baton.ai.config.BatonAiProperties.CliProviderProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliAiClientsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void agyCliClientAutoDiscoversLocalBinaryAndNormalizesGemini4Model(@TempDir Path tempDir) throws IOException {
        Path fakeAgy = tempDir.resolve("agy");
        Files.writeString(fakeAgy, "#!/bin/sh\n");
        assertThat(fakeAgy.toFile().setExecutable(true)).isTrue();

        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        CliExecutor fakeExecutor = (cmd, stdin, timeout) -> {
            capturedCmd.set(cmd);
            return new CliResult(0, """
                    {"conversation_id":"123","status":"SUCCESS","response":"PONG\\n"}
                    """, "");
        };

        CliProviderProperties props = new CliProviderProperties("agy", "gemini-4-carbon-high", Duration.ofSeconds(30));
        AgyCliClient client = new AgyCliClient(props, fakeExecutor, objectMapper, fakeAgy);

        String reply = client.call("- summarize baton", "gemini-4-carbon");

        assertThat(reply).isEqualTo("PONG");
        assertThat(capturedCmd.get()).containsExactly(
                fakeAgy.toAbsolutePath().toString(),
                "--prompt=- summarize baton",
                "--model=gemini-4-carbon-high",
                "--output-format=json",
                "--disable-slash-commands"
        );
    }

    @Test
    void agyCliClientFallsBackToPathWhenLocalDefaultBinaryMissing(@TempDir Path tempDir) {
        Path missingBinary = tempDir.resolve("missing-agy");
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        CliExecutor fakeExecutor = (cmd, stdin, timeout) -> {
            capturedCmd.set(cmd);
            return new CliResult(0, """
                    {"status":"SUCCESS","response":"OK"}
                    """, "");
        };

        CliProviderProperties props = new CliProviderProperties("agy", "gemini-4-neon", Duration.ofSeconds(30));
        AgyCliClient client = new AgyCliClient(props, fakeExecutor, objectMapper, missingBinary);

        assertThat(client.call("test")).isEqualTo("OK");
        assertThat(capturedCmd.get()).containsExactly(
                "agy",
                "--prompt=test",
                "--model=gemini-4-neon-high",
                "--output-format=json",
                "--disable-slash-commands"
        );
    }

    @Test
    void claudeCliClientParsesResultAndRejectsFlagLikeModel() {
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        CliExecutor fakeExecutor = (cmd, stdin, timeout) -> {
            capturedCmd.set(cmd);
            return new CliResult(0, """
                    {"result":"Hello from Claude CLI","is_error":false}
                    """, "");
        };

        CliProviderProperties props = new CliProviderProperties("claude", "", Duration.ofSeconds(30));
        ClaudeCliClient client = new ClaudeCliClient(props, fakeExecutor, objectMapper);

        String reply = client.call("Explain S1.2", "sonnet");

        assertThat(reply).isEqualTo("Hello from Claude CLI");
        assertThat(capturedCmd.get()).containsExactly(
                "claude", "-p", "--output-format", "json",
                "--no-session-persistence", "--tools", "",
                "--model", "sonnet", "--", "Explain S1.2"
        );

        assertThatThrownBy(() -> client.call("hi", "--dangerously-skip-permissions"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void codexCliClientPipesPromptViaStdin() {
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        AtomicReference<String> capturedStdin = new AtomicReference<>();
        CliExecutor fakeExecutor = (cmd, stdin, timeout) -> {
            capturedCmd.set(cmd);
            capturedStdin.set(stdin);
            return new CliResult(0, "  Hello from Codex CLI  \n", "progress log");
        };

        CliProviderProperties props = new CliProviderProperties("codex", "", Duration.ofSeconds(30));
        CodexCliClient client = new CodexCliClient(props, fakeExecutor);

        String reply = client.call("Check health");

        assertThat(reply).isEqualTo("Hello from Codex CLI");
        assertThat(capturedStdin.get()).isEqualTo("Check health");
        assertThat(capturedCmd.get()).containsExactly(
                "codex", "exec", "--ephemeral", "--skip-git-repo-check", "-s", "read-only", "-"
        );
    }

    @Test
    void processCliExecutorHandlesStdinTimeoutAndMissingBinary() {
        ProcessCliExecutor executor = new ProcessCliExecutor();

        CliResult echoResult = executor.execute(List.of("/bin/cat"), "baton-stdin-payload", Duration.ofSeconds(5));
        assertThat(echoResult.exitCode()).isZero();
        assertThat(echoResult.stdout()).isEqualTo("baton-stdin-payload");

        assertThatThrownBy(() -> executor.execute(List.of("non-existent-baton-cli-binary"), null, Duration.ofSeconds(2)))
                .isInstanceOf(AiException.class)
                .hasMessageContaining("Failed to start CLI");

        assertThatThrownBy(() -> executor.execute(List.of("/bin/sleep", "5"), null, Duration.ofMillis(100)))
                .isInstanceOf(AiException.class)
                .hasMessageContaining("timed out");
    }

    @Test
    void processCliExecutorTerminatesDescendantSubprocessesOnTimeout(@TempDir Path tempDir) throws Exception {
        ProcessCliExecutor executor = new ProcessCliExecutor();
        Path pidFile = tempDir.resolve("grandchild.pid");

        assertThatThrownBy(() -> executor.execute(
                List.of("/bin/sh", "-c", "/bin/sleep 30 & echo $! > " + pidFile + "; wait"),
                null,
                Duration.ofMillis(250)
        ))
                .isInstanceOf(AiException.class)
                .hasMessageContaining("timed out");

        assertThat(executor.activeProcessCount()).isZero();
        if (Files.exists(pidFile)) {
            long childPid = Long.parseLong(Files.readString(pidFile).trim());
            ProcessHandle.of(childPid).ifPresent(handle -> assertThat(handle.isAlive()).isFalse());
        }
    }

    @Test
    void validateCliCommandPathEnforcesExpectedBinaryAndCanonicalAbsolutePath() {
        assertThat(CliExecutor.validateCliCommandPath(AiProvider.AGY_CLI, "agy")).isEqualTo("agy");
        assertThat(CliExecutor.validateCliCommandPath(AiProvider.AGY_CLI, "/Users/demo/.gemini/bin/agy"))
                .isEqualTo("/Users/demo/.gemini/bin/agy");
        assertThat(CliExecutor.validateCliCommandPath(AiProvider.GEMINI_CLI, "gemini")).isEqualTo("gemini");
        assertThat(CliExecutor.validateCliCommandPath(AiProvider.GEMINI_CLI, "/opt/homebrew/bin/gemini"))
                .isEqualTo("/opt/homebrew/bin/gemini");
        assertThat(CliExecutor.validateCliCommandPath(AiProvider.CLAUDE_CLI, "/opt/homebrew/bin/claude"))
                .isEqualTo("/opt/homebrew/bin/claude");

        assertThatThrownBy(() -> CliExecutor.validateCliCommandPath(AiProvider.GEMINI_CLI, "/Users/demo/.gemini/bin/agy"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CliExecutor.validateCliCommandPath(AiProvider.AGY_CLI, "/bin/sh"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CliExecutor.validateCliCommandPath(AiProvider.AGY_CLI, "../bin/agy"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CliExecutor.validateCliCommandPath(AiProvider.AGY_CLI, "/opt/../bin/agy"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CliExecutor.validateCliCommandPath(AiProvider.CODEX_CLI, "codex --help"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void geminiCliClientInvokesStandaloneGeminiBinaryAndHandlesLeadingCredentialNotice(@TempDir Path tempDir) throws IOException {
        Path fakeGemini = tempDir.resolve("gemini");
        Files.writeString(fakeGemini, "#!/bin/sh\n");
        assertThat(fakeGemini.toFile().setExecutable(true)).isTrue();

        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        CliExecutor fakeExecutor = (cmd, stdin, timeout) -> {
            capturedCmd.set(cmd);
            return new CliResult(0, """
                    Loaded cached credentials.
                    {"response":"Reply from standalone Gemini CLI\\n","stats":{"totalTokens":42},"error":null}
                    """, "");
        };

        CliProviderProperties props = new CliProviderProperties("gemini", "pro", Duration.ofSeconds(60));
        GeminiCliClient client = new GeminiCliClient(props, fakeExecutor, objectMapper, c -> Optional.of(fakeGemini));

        String reply = client.call("- explain Baton architecture", "flash");

        assertThat(reply).isEqualTo("Reply from standalone Gemini CLI");
        assertThat(capturedCmd.get()).containsExactly(
                fakeGemini.toAbsolutePath().toString(),
                "--prompt=- explain Baton architecture",
                "--model=flash",
                "--output-format=json"
        );
    }

    @Test
    void geminiCliClientOmitsDefaultModelSentinelAndSurfacesStructuredErrors() {
        AtomicReference<List<String>> capturedCmd = new AtomicReference<>();
        CliExecutor okExecutor = (cmd, stdin, timeout) -> {
            capturedCmd.set(cmd);
            return new CliResult(0, """
                    {"response":"Default model reply"}
                    """, "");
        };

        CliProviderProperties props = new CliProviderProperties("gemini", "default", Duration.ofSeconds(30));
        GeminiCliClient client = new GeminiCliClient(props, okExecutor, objectMapper, c -> Optional.empty());

        assertThat(client.call("hello", "default")).isEqualTo("Default model reply");
        assertThat(capturedCmd.get()).containsExactly(
                "gemini",
                "--prompt=hello",
                "--output-format=json"
        );

        assertThatThrownBy(() -> client.call("hello", "--yolo"))
                .isInstanceOf(IllegalArgumentException.class);

        CliExecutor errExecutor = (cmd, stdin, timeout) -> new CliResult(1, """
                {"response":"","error":{"message":"Authentication required: run gemini to login"}}
                """, "");
        GeminiCliClient errClient = new GeminiCliClient(props, errExecutor, objectMapper, c -> Optional.empty());
        assertThatThrownBy(() -> errClient.call("hello"))
                .isInstanceOf(AiException.class)
                .hasMessageContaining("Authentication required");
    }
}
