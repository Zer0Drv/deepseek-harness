package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** One line per JSON-RPC frame. A stalled reader or writer must never strand the caller. */
final class StdioTransport implements AutoCloseable {
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final Set<String> ENV = Set.of("PATH", "LANG", "LC_ALL", "SYSTEMROOT", "TEMP", "TMP", "TMPDIR");
    private final Process process;
    private final Thread writer;
    private final AtomicLong ids = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ConcurrentHashMap<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final ArrayBlockingQueue<byte[]> outbound = new ArrayBlockingQueue<>(64);

    StdioTransport(List<String> command, Path cwd) throws IOException {
        var builder = new ProcessBuilder(List.copyOf(command)).directory(cwd.toFile());
        builder.environment().keySet().removeIf(k -> !ENV.contains(k.toUpperCase(Locale.ROOT)));
        process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        writer = Thread.ofVirtual().name("mcp-writer").start(this::writeLoop);
        Thread.ofVirtual().name("mcp-reader").start(this::readLoop);
    }

    void notify(String method, ObjectNode params) throws IOException {
        send(envelope().put("method", method).set("params", params));
    }

    JsonNode request(String method, ObjectNode params, Duration timeout) throws IOException, InterruptedException {
        long id = ids.incrementAndGet();
        var future = new CompletableFuture<JsonNode>();
        pending.put(id, future);
        try {
            send(envelope().put("id", id).put("method", method).set("params", params));
            var result = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (result.has("error")) {
                var error = result.get("error");
                throw new IOException("MCP " + method + " failed (" + error.path("code").asInt()
                        + "): " + error.path("message").asText());
            }
            if (!result.path("result").isObject()) throw new IOException("Invalid MCP result for " + method);
            return result.get("result");
        } catch (InterruptedException interrupted) {
            try {
                notify("notifications/cancelled", MAPPER.createObjectNode().put("requestId", id));
            } catch (IOException cause) {
                interrupted.addSuppressed(cause);
            }
            throw interrupted;
        } catch (TimeoutException cause) {
            shutdown(cause, false);
            throw new IOException("MCP " + method + " timed out", cause);
        } catch (ExecutionException cause) {
            throw new IOException("MCP connection lost during " + method, cause.getCause());
        } finally {
            pending.remove(id);
        }
    }

    private static ObjectNode envelope() {
        return MAPPER.createObjectNode().put("jsonrpc", "2.0");
    }

    private void send(JsonNode frame) throws IOException {
        if (closed.get()) throw new IOException("MCP transport is closed");
        byte[] data = MAPPER.writeValueAsBytes(frame);
        if (data.length > MAX_FRAME) throw new IOException("MCP request too large");
        if (!outbound.offer(data)) throw new IOException("MCP transport queue full");
        if (closed.get()) throw new IOException("MCP transport is closed");
    }

    private void writeLoop() {
        try (var out = process.getOutputStream()) {
            while (!closed.get()) {
                out.write(outbound.take());
                out.write('\n');
                out.flush();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException cause) {
            shutdown(cause, false);
        }
    }

    private void readLoop() {
        try (var in = process.getInputStream()) {
            var line = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int size; (size = in.read(buf)) != -1; ) {
                for (int i = 0; i < size; i++) {
                    if (buf[i] == '\n') {
                        if (line.size() > 0) receive(line.toByteArray());
                        line.reset();
                    } else {
                        if (line.size() == MAX_FRAME) throw new IOException("MCP response too large");
                        line.write(buf[i]);
                    }
                }
            }
            throw new EOFException("MCP server disconnected");
        } catch (IOException | RuntimeException cause) {
            shutdown(cause, false);
        }
    }

    private void receive(byte[] line) throws IOException {
        JsonNode frame = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(line);
        if (frame == null || !"2.0".equals(frame.path("jsonrpc").asText())) {
            throw new IOException("Invalid MCP envelope");
        }
        var id = frame.path("id");
        if (frame.has("method")) {
            if (id.isMissingNode()) return; // notification
            var reply = envelope();
            reply.set("id", id);
            if ("ping".equals(frame.path("method").asText())) {
                reply.putObject("result");
            } else {
                reply.putObject("error").put("code", -32601).put("message", "Method not supported");
            }
            send(reply);
        } else if (id.isIntegralNumber() && id.canConvertToLong()) {
            var future = pending.get(id.longValue());
            if (future != null) future.complete(frame);
        } else {
            throw new IOException("Invalid MCP response id");
        }
    }

    @Override
    public void close() {
        shutdown(new IOException("MCP transport closed"), true);
    }

    private void shutdown(Throwable cause, boolean graceful) {
        if (!closed.compareAndSet(false, true)) return;
        pending.values().forEach(future -> future.completeExceptionally(cause));
        var children = process.descendants().toList();
        writer.interrupt(); // Writer closes stdin, allowing the server to dispose its resources on EOF.
        if (graceful) {
            try {
                process.waitFor(750, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) process.destroyForcibly();
    }
}
