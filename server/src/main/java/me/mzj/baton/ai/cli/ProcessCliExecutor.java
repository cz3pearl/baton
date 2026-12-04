package me.mzj.baton.ai.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import me.mzj.baton.ai.AiException;

public class ProcessCliExecutor implements CliExecutor {

    @Override
    public CliResult execute(List<String> command, String stdinInput, Duration timeout) {
        if (command == null || command.isEmpty() || command.getFirst() == null || command.getFirst().isBlank()) {
            throw new IllegalArgumentException("CLI command must not be empty");
        }

        Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
                ? timeout
                : Duration.ofSeconds(180);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().remove("CLAUDECODE");

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new AiException(
                    "Failed to start CLI '" + command.getFirst() + "': ensure it is installed and on PATH (" + e.getMessage() + ")",
                    e
            );
        }

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> stdoutFuture = executor.submit(() -> readAll(process.getInputStream()));
            Future<String> stderrFuture = executor.submit(() -> readAll(process.getErrorStream()));

            try (OutputStream stdin = process.getOutputStream()) {
                if (stdinInput != null && !stdinInput.isEmpty()) {
                    stdin.write(stdinInput.getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                }
            } catch (IOException ignored) {
                // Child process may close stdin early before reading all input; exit code and stderr will report any failure.
            }

            boolean finished = process.waitFor(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new AiException("CLI '" + command.getFirst() + "' timed out after " + effectiveTimeout);
            }

            String stdout = stdoutFuture.get();
            String stderr = stderrFuture.get();
            return new CliResult(process.exitValue(), stdout, stderr);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new AiException("CLI '" + command.getFirst() + "' execution was interrupted", e);
        } catch (ExecutionException e) {
            process.destroyForcibly();
            throw new AiException("Failed reading output from CLI '" + command.getFirst() + "'", e.getCause());
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
