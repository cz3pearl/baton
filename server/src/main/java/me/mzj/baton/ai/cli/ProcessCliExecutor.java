package me.mzj.baton.ai.cli;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import me.mzj.baton.ai.AiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ProcessCliExecutor implements CliExecutor {

    private static final Logger log = LoggerFactory.getLogger(ProcessCliExecutor.class);

    private final Set<Process> activeProcesses = ConcurrentHashMap.newKeySet();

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

        activeProcesses.add(process);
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
                destroyProcessTree(process);
                throw new AiException("CLI '" + command.getFirst() + "' timed out after " + effectiveTimeout);
            }

            String stdout = stdoutFuture.get();
            String stderr = stderrFuture.get();
            return new CliResult(process.exitValue(), stdout, stderr);
        } catch (InterruptedException e) {
            destroyProcessTree(process);
            Thread.currentThread().interrupt();
            throw new AiException("CLI '" + command.getFirst() + "' execution was interrupted", e);
        } catch (ExecutionException e) {
            destroyProcessTree(process);
            throw new AiException("Failed reading output from CLI '" + command.getFirst() + "'", e.getCause());
        } finally {
            activeProcesses.remove(process);
        }
    }

    @PreDestroy
    public void shutdownActiveProcesses() {
        if (activeProcesses.isEmpty()) {
            return;
        }
        log.info("Cleaning up {} active CLI subprocess(es) on shutdown", activeProcesses.size());
        for (Process process : List.copyOf(activeProcesses)) {
            destroyProcessTree(process);
            activeProcesses.remove(process);
        }
    }

    int activeProcessCount() {
        return activeProcesses.size();
    }

    static void destroyProcessTree(Process process) {
        if (process == null) {
            return;
        }
        List<ProcessHandle> initialDescendants = process.descendants().toList();
        for (ProcessHandle child : initialDescendants) {
            child.destroyForcibly();
        }
        process.destroyForcibly();
        for (ProcessHandle child : process.descendants().toList()) {
            child.destroyForcibly();
        }

        boolean interrupted = false;
        try {
            process.waitFor(2, TimeUnit.SECONDS);
            for (ProcessHandle child : initialDescendants) {
                if (child.isAlive()) {
                    try {
                        child.onExit().get(500, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        interrupted = true;
                        break;
                    } catch (Exception ignored) {
                        // Best-effort wait for descendant exit
                    }
                }
            }
        } catch (InterruptedException ie) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
