package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.security.ShellSandbox;
import io.github.zer0drv.dsh.security.Workspace;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A single turn owns this noninteractive shell. A failed exchange always discards the process. */
final class PersistentShell implements AutoCloseable {
    private static final int LIMIT = 51_200;
    private final Workspace workspace;
    private final ShellSandbox sandbox;
    private final ReentrantLock lock = new ReentrantLock();
    private Process child;
    private BufferedInputStream output;
    private boolean closed;

    PersistentShell(Workspace workspace, ShellSandbox sandbox) {
        this.workspace = workspace;
        this.sandbox = sandbox;
    }

    String run(String command, int timeoutMs) throws Exception {
        lock.lockInterruptibly();
        try {
            if (closed) throw new IllegalStateException("Persistent shell closed");
            if (child != null && !child.isAlive()) reset();
            Shell.approve(workspace, sandbox, workspace.root(), command, timeoutMs, child == null ? "new" : "retained");
            if (child == null) {
                child = sandbox.start(workspace.root(), workspace.root(), List.of("/bin/bash", "--noprofile", "--norc"));
                output = new BufferedInputStream(child.getInputStream());
            }
            Process running = child;
            BufferedInputStream responses = output;
            var exchange = new FutureTask<>(() -> exchange(command, running, responses));
            Thread.ofVirtual().name("persistent-bash").start(exchange);
            try {
                String result = exchange.get(timeoutMs, TimeUnit.MILLISECONDS);
                if (!child.isAlive()) reset();
                return result;
            } catch (InterruptedException | TimeoutException | ExecutionException failure) {
                exchange.cancel(true);
                reset();
                if (failure instanceof TimeoutException) throw new TimeoutException("Persistent Bash timed out and reset");
                if (failure instanceof ExecutionException && failure.getCause() instanceof Exception cause) throw cause;
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    private String exchange(String command, Process process, BufferedInputStream responses)
            throws IOException, InterruptedException {
        // A single quoted argument keeps multiline scripts separate from the completion record.
        // Redirect stdin only for eval so a foreground read cannot consume the next instruction.
        String nonce = UUID.randomUUID().toString();
        String script = "builtin eval -- '" + command.replace("'", "'\\''") + "' </dev/null; "
                + "builtin printf '\\036" + nonce + ":%d\\037' \"$?\"\n";
        var input = process.getOutputStream();
        input.write(script.getBytes(UTF_8));
        input.flush();

        var marker = (nonce + ":").getBytes(US_ASCII);
        var bytes = new ByteArrayOutputStream();
        boolean clipped = false;
        for (int b; (b = responses.read()) != -1;) {
            if (b == 0x1e) {
                responses.mark(marker.length + 1);
                if (Arrays.equals(marker, responses.readNBytes(marker.length))) {
                    int status = readStatus(responses);
                    return format(bytes, clipped) + "\n[Command finished with exit code " + status + "]";
                }
                responses.reset();
            }
            if (bytes.size() < LIMIT) bytes.write(b);
            else clipped = true;
        }
        int status = process.waitFor();
        String result = format(bytes, clipped);
        Shell.checkLauncher(sandbox, status, result);
        return result + "\n[shell exited: code " + status + "]";
    }

    private static int readStatus(BufferedInputStream responses) throws IOException {
        int status = 0;
        for (int n = 0; n <= 3; n++) {
            int digit = responses.read();
            if (digit == 0x1f && n > 0 && status <= 255) return status;
            if (digit < '0' || digit > '9') break;
            status = status * 10 + digit - '0';
        }
        throw new IOException("Invalid shell completion record");
    }

    private static String format(ByteArrayOutputStream bytes, boolean clipped) {
        return bytes.toString(UTF_8) + (clipped ? "\n[truncated]" : "");
    }

    private void reset() throws IOException, InterruptedException {
        if (child == null) return;
        ShellSandbox.stop(child);
        child = null;
        output.close();
        output = null;
    }

    @Override public void close() throws IOException, InterruptedException {
        lock.lock();
        try {
            closed = true;
            reset();
        } finally {
            lock.unlock();
        }
    }
}
