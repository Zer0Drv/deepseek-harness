package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Streamable HTTP POST transport with JSON and server-sent event responses. */
final class HttpTransport implements McpTransport {
    private final URI endpoint;
    private final HttpClient client;
    private final AtomicLong ids = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile String protocol;
    private volatile String session;

    HttpTransport(URI endpoint) {
        String host = endpoint.getHost();
        boolean local = host != null && Set.of("localhost", "127.0.0.1", "[::1]").contains(host.toLowerCase(Locale.ROOT));
        if (host == null || endpoint.getUserInfo() != null || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null || endpoint.getPort() > 65535 || endpoint.getPort() == 0
                || !("https".equalsIgnoreCase(endpoint.getScheme())
                || local && "http".equalsIgnoreCase(endpoint.getScheme()))) {
            throw new IllegalArgumentException("Use an HTTPS MCP endpoint or loopback HTTP without credentials, query or fragment");
        }
        this.endpoint = endpoint;
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    @Override
    public void notify(String method, ObjectNode params) throws IOException, InterruptedException {
        post(method, params, null, Duration.ofSeconds(15));
    }

    @Override
    public JsonNode request(String method, ObjectNode params, Duration timeout) throws IOException, InterruptedException {
        return post(method, params, ids.incrementAndGet(), timeout);
    }

    private HttpRequest.Builder requestBuilder(Duration timeout) {
        var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Accept", "application/json, text/event-stream");
        if (protocol != null) request.header("MCP-Protocol-Version", protocol);
        if (session != null) request.header("Mcp-Session-Id", session);
        return request;
    }

    private JsonNode post(String method, ObjectNode params, Long id, Duration timeout)
            throws IOException, InterruptedException {
        if (closed.get()) throw new IOException("MCP transport is closed");
        var frame = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        if (id != null) frame.put("id", id);
        frame.set("params", params);
        byte[] payload = MAPPER.writeValueAsBytes(frame);
        if (payload.length > MAX_FRAME) throw new IOException("MCP request too large");
        var request = requestBuilder(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();

        // HttpRequest.timeout alone does not bound consumption of a streaming body.
        var task = new FutureTask<>(() -> exchange(request, id, method));
        Thread.ofVirtual().name("mcp-http").start(task);
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeoutFailure) {
            throw new IOException("MCP " + method + " timed out", timeoutFailure);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IOException io) throw io;
            throw new IOException("MCP HTTP exchange failed", failure.getCause());
        } finally {
            task.cancel(true);
        }
    }

    private JsonNode exchange(HttpRequest request, Long id, String method) throws IOException, InterruptedException {
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var in = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("MCP " + method + " returned HTTP " + response.statusCode());
            }
            if (id == null) return null;
            var media = response.headers().firstValue("Content-Type").orElse("")
                    .split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
            JsonNode frame = switch (media) {
                case "application/json" -> {
                    var bytes = in.readNBytes(MAX_FRAME + 1);
                    if (bytes.length > MAX_FRAME) throw new IOException("MCP response too large");
                    yield parse(bytes);
                }
                case "text/event-stream" -> receiveEvents(new BufferedInputStream(in), id);
                default -> throw new IOException("Expected an MCP JSON or event-stream response");
            };
            if (!matches(frame, id)) throw new IOException("Unexpected MCP response id");
            var result = McpTransport.result(method, frame);
            if ("initialize".equals(method)) {
                String header = response.headers().firstValue("Mcp-Session-Id").orElse(null);
                if (header != null && !header.matches("[!-~]{1,1024}")) throw new IOException("Invalid MCP session id");
                String negotiated = result.path("protocolVersion").asText();
                if (!negotiated.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                    throw new IOException("Invalid MCP protocol version");
                }
                protocol = negotiated;
                session = header;
            }
            return result;
        }
    }

    private static boolean matches(JsonNode frame, long id) {
        JsonNode value = frame.path("id");
        return !frame.has("method") && value.isIntegralNumber() && value.canConvertToLong() && value.longValue() == id;
    }

    private static JsonNode parse(byte[] bytes) throws IOException {
        JsonNode frame = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        if (frame == null || !"2.0".equals(frame.path("jsonrpc").asText())) {
            throw new IOException("Invalid MCP response");
        }
        return frame;
    }

    private static JsonNode receiveEvents(InputStream in, long id) throws IOException {
        var line = new ByteArrayOutputStream();
        var data = new ByteArrayOutputStream();
        for (int ch; (ch = in.read()) >= 0; ) {
            if (line.size() + data.size() > MAX_FRAME) throw new IOException("MCP event too large");
            if (ch != '\n') {
                if (ch != '\r') line.write(ch);
                continue;
            }
            String field = line.toString(StandardCharsets.UTF_8);
            line.reset();
            if (field.startsWith("data:")) {
                String value = field.substring(field.startsWith("data: ") ? 6 : 5);
                data.write(value.getBytes(StandardCharsets.UTF_8));
                data.write('\n');
            } else if (field.isEmpty() && data.size() > 0) {
                var frame = parse(data.toByteArray());
                if (matches(frame, id)) return frame;
                data.reset(); // notifications can precede a reply
            }
        }
        throw new IOException("MCP event stream ended without a matching response");
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            if (session != null) {
                var request = requestBuilder(Duration.ofSeconds(2)).DELETE().build();
                try (var ignored = client.send(request, HttpResponse.BodyHandlers.ofInputStream()).body()) {
                    // Session termination is optional. Ignore unavailable or unsupported DELETE.
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Best effort while disposing the client.
        } finally {
            client.shutdownNow();
        }
    }
}
