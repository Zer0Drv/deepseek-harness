package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.security.ShellSandbox;
import io.github.zer0drv.dsh.security.Workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Shell {
    private Shell() {}

    static void approve(Workspace workspace, ShellSandbox sandbox, Path cwd, String command, int timeoutMs,
                        String state) throws Exception {
        if (command.indexOf(0) >= 0) throw new IllegalArgumentException("NUL in command");
        // Ensure a displayed approval request cannot reorder or hide parts of the command.
        if (command.codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT)
                || cwd.toString().codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT)) {
            throw new IllegalArgumentException("Invisible formatting characters in shell request");
        }
        // JSON quotes terminal controls such as ESC and newlines.
        var request = MAPPER.createObjectNode().put("cwd", cwd.toString()).put("command", command)
                .put("timeoutMs", timeoutMs).put("writeSandbox", sandbox.backend());
        if (!state.equals("one-shot")) {
            request.remove("cwd");
            request.put("persistentShellState", state).put("initialDirectory", cwd.toString());
        }
        if (!sandbox.backend().equals("off")) request.put("writableWorkspace", workspace.root().toString());
        workspace.approveShell("Run Bash with host read and network access: " + request);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        workspace.resolve(cwd.toString(), false);
    }

    static String run(Workspace workspace, ShellSandbox sandbox, Path cwd, String command, int timeoutMs) throws Exception {
        approve(workspace, sandbox, cwd, command, timeoutMs, "one-shot");
        Process process = sandbox.start(workspace.root(), cwd,
                List.of("/bin/bash", "--noprofile", "--norc", "-c", command));
        try {
            process.getOutputStream().close();
            var capture = new FutureTask<>(() -> capture(process));
            Thread.startVirtualThread(capture);
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) throw new TimeoutException("Shell timed out");
            String output = capture.get(2, TimeUnit.SECONDS);
            int status = process.exitValue();
            checkLauncher(sandbox, status, output);
            return "exit_code=" + status + "\n" + output;
        } finally {
            ShellSandbox.stop(process);
            process.getInputStream().close();
        }
    }

    static void checkLauncher(ShellSandbox sandbox, int status, String output) throws IOException {
        if ((status == 125 && sandbox.backend().equals("landlock") && output.startsWith("landlock-run: "))
                || (status != 0 && sandbox.backend().equals("bwrap") && output.startsWith("bwrap: "))) {
            throw new IOException("Native shell launcher failed (" + sandbox.backend() + "): " + output);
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
