package io.github.zer0drv.dsh.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static java.nio.charset.StandardCharsets.US_ASCII;

/**
 * Applies a host-selected Linux write policy to an already approved command.
 * Every native invocation probes the requested backend. No backend switch or unconfined retry is permitted.
 */
public final class ShellSandbox {
    private static final String LANDLOCK = "landlock:";
    private final Path launcher;
    private final String backend;

    public ShellSandbox(String setting) {
        if ("off".equals(setting)) {
            launcher = null;
            backend = "off";
        } else if ("bwrap".equals(setting)) {
            launcher = Path.of("/usr/bin/bwrap");
            backend = "bwrap";
        } else if (setting != null && setting.startsWith(LANDLOCK)) {
            launcher = Path.of(setting.substring(LANDLOCK.length()));
            if (!launcher.isAbsolute()) throw new IllegalArgumentException("Expected an absolute landlock-run path");
            backend = "landlock";
        } else {
            throw new IllegalArgumentException("Shell sandbox must be off, bwrap or landlock:/absolute/path/to/landlock-run");
        }
    }

    /** Stable backend name for the approval prompt and tool description. */
    public String backend() { return backend; }

    /**
     * Start a foreground process. Host reads and network access remain available under both native profiles.
     * The caller owns the process, input, output and termination.
     */
    public Process start(Path root, Path cwd, List<String> argv) throws IOException, InterruptedException {
        var command = new ArrayList<String>();
        if (launcher != null) {
            if (!"Linux".equals(System.getProperty("os.name"))) {
                throw new IOException("Native shell isolation requires Linux");
            }
            if (root.getParent() == null || root.equals(Path.of("/tmp")) || !root.toRealPath().equals(root)
                    || !cwd.toRealPath().equals(cwd) || !cwd.startsWith(root)) {
                throw new IOException("Expected a physical project directory and working directory inside it");
            }
            Path runner = launcher.toRealPath();
            if (runner.startsWith(root) || !Files.isRegularFile(runner) || !Files.isExecutable(runner)) {
                throw new IOException("Install the trusted sandbox launcher outside the writable workspace");
            }
            command.add(runner.toString());
            if (backend.equals("bwrap")) {
                // Match the local provider's workspace-write mounts and private temporary directory.
                command.addAll(List.of("--ro-bind", "/", "/", "--dev", "/dev", "--unshare-pid",
                        "--proc", "/proc", "--die-with-parent", "--tmpfs", "/tmp",
                        "--bind", root.toString(), root.toString(), "--chdir", cwd.toString(), "--"));
                var trial = new ArrayList<>(command);
                trial.add("/usr/bin/true");
                probe(trial, cwd, "");
            } else {
                probe(List.of(runner.toString(), "--probe"), cwd, "landlock: fully enforced\n");
                // Keep host /tmp read-only. Unlike a private bwrap tmpfs, it is shared with other processes.
                command.addAll(List.of("--ro", "/", "--rw", "/dev/null", "--rw", root.toString(), "--"));
            }
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        command.addAll(argv);
        return builder(command, cwd).redirectErrorStream(true).start();
    }

    private static ProcessBuilder builder(List<String> command, Path cwd) {
        var builder = new ProcessBuilder(command).directory(cwd.toFile());
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("LANG", "C.UTF-8");
        return builder;
    }

    private void probe(List<String> command, Path cwd, String expected) throws IOException, InterruptedException {
        Process child = builder(command, cwd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var reader = new FutureTask<>(() -> {
            try (var stream = child.getInputStream()) {
                return new String(stream.readNBytes(256), US_ASCII);
            }
        });
        Thread.ofVirtual().name("shell-sandbox-probe").start(reader);
        try {
            child.getOutputStream().close();
            if (!child.waitFor(3, TimeUnit.SECONDS)) throw new TimeoutException();
            if (child.exitValue() != 0 || !expected.equals(reader.get(1, TimeUnit.SECONDS))) {
                throw new IOException("Cannot enforce " + backend + " shell sandbox. Check launcher and kernel support.");
            }
        } catch (TimeoutException | ExecutionException failure) {
            throw new IOException("Failed to verify " + backend + " shell sandbox. Command refused.", failure);
        } finally {
            reader.cancel(true);
            stop(child);
        }
    }

    /** Stop the owned process tree and wait for the direct child, including during caller cancellation. */
    public static void stop(Process child) throws IOException, InterruptedException {
        if (!child.isAlive()) return;
        child.descendants().forEach(ProcessHandle::destroyForcibly);
        child.toHandle().destroyForcibly();
        if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IOException("Could not confirm shell process termination");
    }
}
