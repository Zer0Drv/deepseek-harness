package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class DeepSeekTest {
    private static final String START = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{}}}\n\n";
    private static final String STOP = "data: {\"type\":\"message_stop\"}\n\n";
    private static final String TEXT = """
            event: content_block_start
            data: {"type":"content_block_start","index":3,"content_block":{"type":"text","text":"你"}}

            data: {"type":"content_block_delta","index":3,
            data: "delta":{"type":"text_delta","text":"好"}}

            data: {"type":"content_block_stop","index":3}

            """;
    private static final String FINISH = "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}\n\n";
    private static final String SUCCESS = START + TEXT + FINISH + STOP;

    private HttpServer http;
    private String base;
    private final ArrayNode history = MAPPER.createArrayNode();
    private final ArrayNode tools = MAPPER.createArrayNode();

    @BeforeEach
    void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.start();
        base = "http://127.0.0.1:" + http.getAddress().getPort();
        history.addObject().put("role", "user").put("content", "hello");
    }

    @AfterEach
    void stop() {
        http.stop(0);
    }

    private DeepSeek client() {
        return new DeepSeek(base, "example-token", null);
    }

    private static void send(HttpExchange exchange, int status, String text) throws IOException {
        try (exchange) {
            byte[] bytes = text.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Test
    void honorsOneRequestOutputLimitAndRetainsTheDefault() throws Exception {
        var request = new AtomicReference<JsonNode>();
        http.createContext("/v1/messages", exchange -> {
            request.set(MAPPER.readTree(exchange.getRequestBody()));
            send(exchange, 200, SUCCESS);
        });
        var model = client();
        assertThrows(IllegalArgumentException.class, () -> model.complete("", history, tools, t -> {}, -1));
        assertNull(request.get());
        model.complete("", history, tools, t -> {}, 137);
        assertEquals(137, request.get().path("max_tokens").asInt());
        model.complete("", history, tools, t -> {});
        assertEquals(256_000, request.get().path("max_tokens").asInt());
    }

    @Test
    void buildsMessagesRequestAndStreamsOnlyText() throws Exception {
        var request = new AtomicReference<JsonNode>();
        var headers = new AtomicReference<List<String>>();
        var chunks = new ArrayList<String>();
        tools.addObject().put("name", "echo").putObject("input_schema").put("type", "object");
        http.createContext("/anthropic/v1/messages", exchange -> {
            var h = exchange.getRequestHeaders();
            headers.set(List.of(exchange.getRequestMethod(), h.getFirst("x-api-key"), h.getFirst("anthropic-version")));
            request.set(MAPPER.readTree(exchange.getRequestBody()));
            String thinking = """
                    : heartbeat

                    data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"internal"}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig"}}

                    data: {"type":"content_block_stop","index":0}

                    """;
            send(exchange, 200, (START + thinking + TEXT + FINISH + STOP).replace("\n", "\r\n"));
        });
        var client = new DeepSeek(base + "/anthropic/v1///", "example-token", null);
        var result = client.complete("instructions", history, tools, chunks::add);
        assertEquals(List.of("POST", "example-token", "2023-06-01"), headers.get());
        assertEquals("deepseek-flash", request.get().path("model").asText());
        assertTrue(request.get().path("stream").asBoolean());
        assertEquals("instructions", request.get().path("system").asText());
        assertEquals("high", request.get().at("/output_config/effort").asText());
        assertEquals(history, request.get().path("messages"));
        assertEquals(tools, request.get().path("tools"));
        assertEquals(List.of("你", "好"), chunks);
        assertEquals("internal", result.at("/0/thinking").asText());
        assertEquals("sig", result.at("/0/signature").asText());
        assertEquals("你好", result.at("/1/text").asText());
    }

    @Test
    void joinsToolInputAndOrdersResultsWithoutChangingStoredHistory() throws Exception {
        var captured = new AtomicReference<JsonNode>();
        http.createContext("/v1/messages", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody()));
            send(exchange, 200, START + """
                    data: {"type":"content_block_start","index":6,"content_block":{"type":"tool_use","name":"echo","id":"c2","input":{}}}

                    data: {"type":"content_block_delta","index":6,"delta":{"type":"input_json_delta","partial_json":"{\\"n\\":"}}

                    data: {"type":"content_block_delta","index":6,"delta":{"type":"input_json_delta","partial_json":"7}"}}

                    data: {"type":"content_block_stop","index":6}

                    data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}

                    """ + STOP);
        });
        var assistant = history.addObject().put("role", "assistant").putArray("content");
        assistant.addObject().put("type", "text").put("text", "");
        assistant.addObject().put("type", "tool_use").put("id", "c1").put("name", "echo").putObject("input");
        var user = history.addObject().put("role", "user").putArray("content");
        user.addObject().put("type", "text").put("text", "go on");
        user.addObject().put("type", "tool_result").put("tool_use_id", "c1").put("content", "ok");
        var original = history.deepCopy();
        var result = new DeepSeek(base, null, "model", "off").complete("", history, tools, text -> fail());
        assertEquals(original, history);
        assertEquals("tool_use", captured.get().at("/messages/1/content/0/type").asText());
        assertEquals("tool_result", captured.get().at("/messages/2/content/0/type").asText());
        assertEquals("disabled", captured.get().at("/thinking/type").asText());
        assertFalse(captured.get().has("output_config"));
        assertEquals("c2", result.at("/0/id").asText());
        assertEquals(7, result.at("/0/input/n").asInt());
    }

    @Test
    void optsInToFileReferencesAndToolUpdatesOnlyWhenPresent() throws Exception {
        var beta = new AtomicReference<String>();
        http.createContext("/v1/messages", exchange -> {
            exchange.getRequestBody().readAllBytes();
            beta.set(exchange.getRequestHeaders().getFirst("anthropic-beta"));
            send(exchange, 200, SUCCESS);
        });
        client().complete("", history, tools, text -> {});
        assertNull(beta.get());
        history.addObject().put("role", "user").putArray("content")
                .addObject().put("type", "image").putObject("source").put("type", "file").put("file_id", "img");
        history.addObject().put("role", "system").putArray("content")
                .addObject().put("type", "tool_addition").putObject("tool")
                .put("type", "tool_reference").put("name", "echo");
        client().complete("", history, tools, text -> {});
        assertEquals("files-api-2025-04-14,mid-conversation-tool-changes-2026-07-01", beta.get());
    }

    @Test
    void retriesTransientFailuresOnlyBeforeVisibleOutput() throws Exception {
        var calls = new AtomicInteger();
        http.createContext("/v1/messages", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int attempt = calls.incrementAndGet();
            switch (attempt) {
                case 1 -> send(exchange, 429, "busy");
                case 2 -> send(exchange, 200, START);
                case 3 -> send(exchange, 200, SUCCESS);
                default -> send(exchange, 200, START + TEXT);
            }
        });
        var output = new StringBuilder();
        client().complete("", history, tools, output::append);
        assertEquals(3, calls.get());
        assertEquals("你好", output.toString());
        IOException failure = assertThrows(IOException.class, () -> client().complete("", history, tools, output::append));
        assertTrue(failure.getMessage().contains("STREAM_CLOSED"));
        assertEquals(4, calls.get());
        assertEquals("你好你好", output.toString());
    }

    @Test
    void refusesRedirectsAndDoesNotExposeSecrets() {
        var calls = new AtomicInteger();
        http.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int attempt = calls.incrementAndGet();
            exchange.getResponseHeaders().set("Location", base + "/other");
            send(exchange, attempt == 1 ? 307 : 401, "example-token");
        });
        for (String expected : List.of("HTTP_307", "AUTH")) {
            IOException error = assertThrows(IOException.class, () -> client().complete("", history, tools, text -> fail()));
            assertTrue(error.getMessage().contains(expected));
            assertFalse(error.getMessage().contains("example-token"));
        }
        assertEquals(2, calls.get());
        for (String bad : List.of("https://user:secret@host", "https://host/?secret", "http://host/#secret", "file:///secret")) {
            var error = assertThrows(IllegalArgumentException.class, () -> new DeepSeek(bad, null, null));
            assertFalse(error.getMessage().contains("secret"));
        }
        var noKey = new DeepSeek(null, null, null);
        assertTrue(assertThrows(IOException.class, () -> noKey.complete("", history, tools, text -> fail()))
                .getMessage().contains("MISSING_CREDENTIAL"));
        var badKey = new DeepSeek(base, "example-token\n", null);
        assertFalse(assertThrows(IOException.class, () -> badKey.complete("", history, tools, text -> fail()))
                .getMessage().contains("example-token"));
    }

    @Test
    void rejectsMalformedStreamAndUnmatchedTools() {
        for (var data : List.of(TEXT, START + FINISH + STOP.strip(), START + TEXT + TEXT,
                START + "event: ping\n" + STOP, START + TEXT + STOP,
                START + TEXT + FINISH.replace("end_turn", "max_tokens") + STOP)) {
            var stream = new MessagesStream(text -> {});
            assertThrows(IOException.class, () -> stream.read(
                    new ByteArrayInputStream(data.getBytes(UTF_8)), Duration.ofSeconds(1)));
        }
        history.addObject().put("role", "assistant").putArray("content")
                .addObject().put("type", "tool_use").put("id", "a");
        var error = assertThrows(IOException.class, () -> client().complete("", history, tools, text -> fail()));
        assertTrue(error.getMessage().contains("INVALID_REQUEST"));
    }

    @Test
    void refusesTruncatedOrAmbiguousToolInput() {
        for (String partial : List.of("{", "[]", "{}{}", "null")) {
            String wire = START + """
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"x","name":"echo","input":{}}}

                    data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"%s"}}

                    data: {"type":"content_block_stop","index":0}

                    """.formatted(partial) + FINISH + STOP;
            var error = assertThrows(IOException.class, () -> new MessagesStream(text -> fail()).read(
                    new ByteArrayInputStream(wire.getBytes(UTF_8)), Duration.ofSeconds(1)));
            assertTrue(error.getMessage().contains("MALFORMED_RESPONSE"));
        }
    }

    @Test
    void interruptsStalledStream() throws Exception {
        var sent = new CountDownLatch(1);
        var close = new CountDownLatch(1);
        var failure = new AtomicReference<Exception>();
        http.createContext("/v1/messages", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(START.getBytes(UTF_8));
                exchange.getResponseBody().flush();
                sent.countDown();
                close.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        var task = Thread.startVirtualThread(() -> {
            try {
                client().complete("", history, tools, text -> fail());
            } catch (Exception e) {
                failure.set(e);
            }
        });
        try {
            assertTrue(sent.await(3, TimeUnit.SECONDS));
            task.interrupt();
            assertTrue(task.join(Duration.ofSeconds(2)));
            assertInstanceOf(InterruptedException.class, failure.get());
        } finally {
            close.countDown();
        }
    }

    @Test
    void limitsIdleTime() {
        InputStream stalled = new InputStream() {
            public int read() {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return -1;
            }
        };
        var error = assertThrows(IOException.class,
                () -> new MessagesStream(s -> {}).read(stalled, Duration.ofMillis(100)));
        assertTrue(error.getMessage().contains("TIMEOUT"));
    }
}
