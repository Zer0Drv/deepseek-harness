package io.github.zer0drv.dsh.sdk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** One bidirectional connection. Only the dispatch thread reads, writes are atomic across sessions. */
public abstract class JsonRpcEndpoint {
    protected final Harness harness;
    protected final Path cwd;
    protected final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Object writeLock = new Object();
    private final ConcurrentHashMap<String, CompletableFuture<JsonNode>> callbacks = new ConcurrentHashMap<>();
    private volatile boolean closing;
    private OutputStream output;
    private boolean initialized;

    protected JsonRpcEndpoint(Harness harness, Path cwd) {
        this.harness = harness;
        this.cwd = cwd.toAbsolutePath().normalize();
    }

    public final void serve(InputStream in, OutputStream out) throws Exception {
        if (output != null) throw new IllegalStateException("Endpoint already used");
        output = out;
        var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        JsonNode shutdownId = null;
        try {
            for (String line; (line = reader.readLine()) != null;) {
                JsonNode frame;
                try {
                    frame = MAPPER.readTree(line);
                } catch (JsonProcessingException invalidFrame) {
                    // A malformed line never consumes any part of the next frame.
                    continue;
                }
                if (frame == null || !"2.0".equals(frame.path("jsonrpc").asText())) continue;
                if (!frame.has("method")) {
                    receiveReply(frame);
                    continue;
                }
                if (!frame.path("method").isTextual()) continue;
                var id = frame.get("id");
                var method = frame.get("method").textValue();
                var params = frame.path("params");
                if (id == null && !isNotification(method)) continue;
                try {
                    if (method.equals("shutdown")) {
                        shutdownId = id;
                        break;
                    }
                    if (method.equals("initialize")) {
                        if (initialized) throw new IllegalArgumentException("Already initialized");
                        reply(id, initialize(params));
                        initialized = true;
                    } else if (!initialized) {
                        error(id, -32002, "Server not initialized");
                    } else {
                        handle(id, method, params);
                    }
                } catch (IllegalArgumentException e) {
                    error(id, -32602, e.getMessage());
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                } catch (Exception e) {
                    // Do not expose arbitrary runtime exception messages on the wire.
                    error(id, -32603, "Cannot complete " + method);
                }
            }
        } finally {
            closing = true;
            callbacks.values().forEach(future -> future.completeExceptionally(new IOException("Client disconnected")));
            workers.shutdown();
            if (!workers.awaitTermination(2, TimeUnit.SECONDS)) {
                workers.shutdownNow();
                if (!workers.awaitTermination(2, TimeUnit.SECONDS)) {
                    throw new IOException("Pending sessions did not stop");
                }
            }
        }
        if (shutdownId != null) reply(shutdownId, object());
    }

    protected abstract ObjectNode initialize(JsonNode params) throws Exception;
    protected abstract void handle(JsonNode id, String method, JsonNode params) throws Exception;
    protected boolean isNotification(String method) { return false; }

    /** Called from a worker, never the reader. Late, duplicate and unrelated replies are ignored. */
    protected final JsonNode request(String method, ObjectNode params) throws IOException, InterruptedException {
        var id = UUID.randomUUID().toString();
        var answer = new CompletableFuture<JsonNode>();
        callbacks.put(id, answer);
        try {
            if (closing) throw new IOException("Client disconnected");
            if (Thread.interrupted()) throw new InterruptedException();
            send(object("id", id, "method", method, "params", params));
            return answer.get();
        } catch (ExecutionException e) {
            throw new IOException("Client did not answer " + method, e.getCause());
        } finally {
            callbacks.remove(id);
        }
    }

    private void receiveReply(JsonNode frame) {
        if (!frame.path("id").isTextual()) return;
        var answer = callbacks.get(frame.get("id").textValue());
        if (answer == null) return;
        if (frame.has("error") || !frame.has("result")) {
            answer.completeExceptionally(new IOException("Invalid or failed client response"));
        } else {
            answer.complete(frame.get("result"));
        }
    }

    protected final void reply(JsonNode id, JsonNode result) {
        if (id != null) send(object("id", id, "result", result));
    }

    protected final void error(JsonNode id, int code, String message) {
        if (id != null) send(object("id", id, "error", object("code", code, "message", message)));
    }

    protected final void notification(String method, JsonNode params) {
        send(object("method", method, "params", params));
    }

    private void send(ObjectNode message) {
        try {
            byte[] bytes = MAPPER.writeValueAsBytes(message.put("jsonrpc", "2.0"));
            synchronized (writeLock) {
                output.write(bytes);
                output.write('\n');
                output.flush();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    protected final void requireWorkspace(JsonNode params) throws IOException {
        if (params.hasNonNull("cwd")) {
            var path = Path.of(required(params, "cwd"));
            if (!path.isAbsolute() || !Files.isSameFile(path, cwd)) {
                throw new IllegalArgumentException("cwd must match the launch workspace");
            }
        }
    }

    protected static String required(JsonNode value, String name) {
        var field = value.path(name);
        if (!field.isTextual() || field.textValue().isBlank()) {
            throw new IllegalArgumentException("Expected a non-empty string for " + name);
        }
        return field.textValue();
    }

    protected static String textInput(JsonNode blocks) {
        if (!blocks.isArray()) throw new IllegalArgumentException("Expected content blocks");
        var text = new StringBuilder();
        for (var block : blocks) {
            if (!"text".equals(block.path("type").asText()) || !block.path("text").isTextual()) {
                throw new IllegalArgumentException("Only text blocks are supported");
            }
            text.append(block.get("text").textValue());
        }
        if (text.toString().isBlank()) throw new IllegalArgumentException("Empty prompt");
        return text.toString();
    }

    protected static ObjectNode object(Object... pairs) {
        var result = MAPPER.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) {
            Object value = pairs[i + 1];
            result.set((String) pairs[i], value instanceof JsonNode n ? n : MAPPER.valueToTree(value));
        }
        return result;
    }

    protected static ObjectNode textBlock(String text) {
        return object("type", "text", "text", text);
    }
}
