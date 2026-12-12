package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Shared transport and SSE framing. Each provider interprets its own data and terminal events. */
abstract class SseStream {
    private static final int ATTEMPTS = 3;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static final ObjectReader JSON = MAPPER.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final int MAX_FRAME = 8 * 1024 * 1024;
    private final Consumer<String> sink;
    final ArrayNode content = MAPPER.createArrayNode();
    private boolean published;

    SseStream(Consumer<String> sink) {
        this.sink = sink;
    }

    abstract boolean accept(String event, String data) throws Failure;

    final void publish(String text) {
        if (!text.isEmpty()) {
            published = true;
            sink.accept(text);
        }
    }

    static ArrayNode post(String provider, HttpRequest request, Supplier<SseStream> decoder)
            throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            SseStream stream = decoder.get();
            Failure failure;
            try {
                HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (var body = response.body()) {
                    int status = response.statusCode();
                    if (status < 200 || status >= 300) {
                        String wait = response.headers().firstValue("retry-after").orElse("");
                        throw Failure.http(status, retryMillis(wait));
                    }
                    return stream.read(body, Duration.ofMinutes(5));
                }
            } catch (Failure e) {
                failure = e;
            } catch (IOException e) {
                failure = new Failure(e instanceof HttpTimeoutException ? "TIMEOUT" : "TRANSPORT", true);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            // Once text has reached a caller, a replay would duplicate visible output.
            if (stream.published || attempt == ATTEMPTS || !failure.retryable || failure.retryMillis > 60_000) {
                throw new IOException(provider + ": " + failure.getMessage());
            }
            Thread.sleep(Math.max(200L << (attempt - 1), failure.retryMillis));
        }
    }

    private record Chunk(String value, IOException failure) {}

    // Bound queued data even for a provider that sends a long line without a newline.
    private static void readBody(InputStream body, ArrayBlockingQueue<Chunk> queue) {
        var input = new InputStreamReader(body, StandardCharsets.UTF_8.newDecoder());
        char[] buffer = new char[4096];
        try {
            try {
                int length;
                while ((length = input.read(buffer)) != -1) queue.put(new Chunk(new String(buffer, 0, length), null));
                queue.put(new Chunk(null, null));
            } catch (IOException e) {
                queue.put(new Chunk(null, e));
            }
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        }
    }

    // HttpRequest.timeout no longer applies after headers. Isolate the read so a caller can
    // interrupt a stalled turn. The caller closes the response body on every exit path.
    final ArrayNode read(InputStream body, Duration idle) throws IOException, InterruptedException {
        var queue = new ArrayBlockingQueue<Chunk>(16);
        Thread reader = Thread.startVirtualThread(() -> readBody(body, queue));
        try {
            var frame = new Frame();
            while (true) {
                Chunk next = queue.poll(idle.toMillis(), TimeUnit.MILLISECONDS);
                if (next == null) throw new Failure("TIMEOUT", true);
                if (next.failure() instanceof java.nio.charset.CharacterCodingException) throw malformed();
                if (next.failure() != null) throw next.failure();
                if (next.value() == null) throw new Failure("STREAM_CLOSED", true);
                if (frame.feed(next.value())) return content;
            }
        } finally {
            reader.interrupt();
        }
    }

    private final class Frame {
        private final StringBuilder line = new StringBuilder();
        private final StringBuilder data = new StringBuilder();
        private String event;
        private boolean afterCr;
        private boolean first = true;

        boolean feed(String chunk) throws Failure {
            for (int i = 0; i < chunk.length(); i++) {
                char c = chunk.charAt(i);
                if (first) {
                    first = false;
                    if (c == '\ufeff') continue;
                }
                boolean crlf = afterCr && c == '\n';
                afterCr = c == '\r';
                if (crlf) continue;
                if (c == '\r' || c == '\n') {
                    if (endLine()) return true;
                    line.setLength(0);
                } else {
                    if (line.length() + data.length() >= MAX_FRAME) throw malformed();
                    line.append(c);
                }
            }
            return false;
        }

        private boolean endLine() throws Failure {
            if (line.isEmpty()) {
                if (!data.isEmpty() && accept(event, data.toString())) return true;
                data.setLength(0);
                event = null;
            } else if (line.indexOf("data:") == 0) {
                if (!data.isEmpty()) data.append('\n');
                int start = line.length() > 5 && line.charAt(5) == ' ' ? 6 : 5;
                data.append(line, start, line.length());
            } else if (line.indexOf("event:") == 0) {
                event = line.substring(6).strip();
            }
            return false;
        }
    }

    static ObjectNode object(String json) throws Failure {
        try {
            if (JSON.readTree(json) instanceof ObjectNode value) return value;
        } catch (JsonProcessingException ignored) {
            // JSON parser messages can include provider output or tool inputs.
        }
        throw malformed();
    }

    static String string(JsonNode node, String key) throws Failure {
        String value = node.path(key).textValue();
        if (value == null) throw malformed();
        return value;
    }

    static Failure malformed() {
        return new Failure("MALFORMED_RESPONSE", false);
    }

    private static long retryMillis(String value) {
        if (value.isEmpty()) return 0;
        if (value.matches("[0-9]+(\\.[0-9]+)?")) return (long) Math.ceil(Double.parseDouble(value) * 1000);
        try {
            var date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            return Math.max(0, date.toInstant().toEpochMilli() - System.currentTimeMillis());
        } catch (DateTimeParseException | ArithmeticException ignored) {
            return 0;
        }
    }

    /** Never surface a server-supplied error body, which could echo the request or credentials. */
    static final class Failure extends IOException {
        final boolean retryable;
        final long retryMillis;

        Failure(String code, boolean retryable) {
            this(code, retryable, 0);
        }

        Failure(String code, boolean retryable, long retryMillis) {
            super(code);
            this.retryable = retryable;
            this.retryMillis = retryMillis;
        }

        static Failure http(int status, long retryMillis) {
            String code = switch (status) {
                case 401, 403 -> "AUTH";
                case 402 -> "QUOTA";
                case 429 -> "RATE_LIMIT";
                case 400, 413 -> "INVALID_REQUEST";
                default -> status >= 500 ? "SERVER" : "HTTP_" + status;
            };
            return new Failure(code + " (HTTP " + status + ")", status >= 500 || status == 429 || status == 408, retryMillis);
        }
    }
}
