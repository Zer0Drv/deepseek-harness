package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.security.Workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Shell {
    private Shell() {}

    static String run(Workspace workspace, Path cwd, String command, int timeoutMs) throws Exception {
        // Ensure a displayed approval request cannot reorder or hide parts of the command.
        if (command.codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT)
                || cwd.toString().codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT)) {
            throw new IllegalArgumentException("Invisible formatting characters in shell request");
        }
        // JSON quotes terminal controls such as ESC and newlines.
        var request = MAPPER.createObjectNode().put("cwd", cwd.toString()).put("command", command)
                .put("timeoutMs", timeoutMs);
        workspace.approveShell("Run unsandboxed bash: " + request);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        workspace.resolve(cwd.toString(), false);
        var builder = new ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", command)
                .directory(cwd.toFile()).redirectErrorStream(true);
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("LANG", "C.UTF-8");
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            var capture = new FutureTask<>(() -> capture(process));
            Thread.startVirtualThread(capture);
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) throw new TimeoutException("Shell timed out");
            return "exit_code=" + process.exitValue() + "\n" + capture.get(2, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            process.getInputStream().close();
        }
    }

    private static String capture(Process process) throws IOException {
        final int cap = 51_200;
        var output = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        try (var stream = process.getInputStream()) {
            for (int n; (n = stream.read(chunk)) != -1;) {
                // Continue draining so a full output pipe never blocks process termination.
                output.write(chunk, 0, Math.min(n, cap - output.size()));
            }
        }
        return output.toString(UTF_8) + (output.size() == cap ? "\n[truncated]" : "");
    }
}
