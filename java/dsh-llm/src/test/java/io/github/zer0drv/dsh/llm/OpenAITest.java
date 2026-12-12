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

class OpenAITest {
    private static final String TEXT = """
            : heartbeat

            data: {"choices":[{"index":0,"delta":{"role":"assistant","content":null}}]}

            data: {"choices":[{"index":0,"delta":{"reasoning_content":"hidden"}}]}

            data: {"choices":[{"index":0,"delta":{"content":"测"}}]}

            data: {"choices":[{"index":0,"delta":{"content":"试"},"finish_reason":null}]}

            """;
    private static final String STOP = """
            data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"choices":[],"usage":{"total_tokens":10}}

            data: [DONE]

            """;
    private static final String CALLS = """
            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"one","type":"function","function":{"name":"read","arguments":"{\\"file_path\\":"}}]}}]}

            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"two","type":"function","function":{"name":"li","arguments":"{"}}]}}]}

            data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"name":"st","arguments":"}"}},{"index":0,"function":{"arguments":"\\"a.txt\\"}"}}]}}]}

            data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

            data: [DONE]

            """;

    private HttpServer http;
    private String base;
    private final ArrayNode history = MAPPER.createArrayNode();
    private final ArrayNode tools = MAPPER.createArrayNode();

    @BeforeEach
    void listen() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.start();
        base = "http://127.0.0.1:" + http.getAddress().getPort();
        history.addObject().put("role", "user").putArray("content")
                .addObject().put("type", "text").put("text", "question");
    }

    @AfterEach
    void stop() {
        http.stop(0);
    }

    private static void send(HttpExchange exchange, int status, String wire) throws IOException {
        try (exchange) {
            byte[] body = wire.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Test
    void sendsCompletionLimitOnlyForTheRequestedStep() throws Exception {
        var captured = new AtomicReference<JsonNode>();
        http.createContext("/v1/chat/completions", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody()));
            send(exchange, 200, TEXT + STOP);
        });
        var model = new OpenAI(base, null, null);
        assertThrows(IllegalArgumentException.class, () -> model.complete("", history, tools, t -> {}, -1));
        assertNull(captured.get());
        model.complete("", history, tools, t -> {}, 128);
        assertEquals(128, captured.get().path("max_completion_tokens").asInt());
        model.complete("", history, tools, t -> {}, 0);
        assertFalse(captured.get().has("max_completion_tokens"));
    }

    @Test
    void functionalModelsDoNotSilentlyIgnoreAnExplicitLimit() throws Exception {
        io.github.zer0drv.dsh.core.Model model = (system, messages, tools, text) -> messages;
        assertSame(history, model.complete("", history, tools, t -> {}, 0));
        assertThrows(IllegalArgumentException.class, () -> model.complete("", history, tools, t -> {}, -1));
        assertThrows(UnsupportedOperationException.class, () -> model.complete("", history, tools, t -> {}, 1));
    }

    @Test
    void selectsExplicitRoutesAndRejectsTypos() {
        assertEquals("openai", Providers.name("OpenAI"));
        assertEquals("local-model", Providers.model("openai", "local-model"));
        assertEquals("custom-model", Providers.model("deepseek", "custom-model"));
        assertThrows(IllegalArgumentException.class, () -> Providers.select("typo", null, "high"));
    }

    @Test
    void supportsCustomRootsAndInlineImages() throws Exception {
        var captured = new AtomicReference<JsonNode>();
        var auth = new AtomicReference<String>();
        var noDeepSeekKey = new AtomicReference<Boolean>();
        http.createContext("/gateway/v1/chat/completions", exchange -> {
            captured.set(MAPPER.readTree(exchange.getRequestBody()));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            noDeepSeekKey.set(!exchange.getRequestHeaders().containsKey("x-api-key"));
            send(exchange, 200, (TEXT + STOP).replace("\n", "\r\n"));
        });
        ((ArrayNode) history.get(0).get("content")).addObject().put("type", "image").putObject("source")
                .put("type", "base64").put("media_type", "image/png").put("data", "YWJj");
        tools.addObject().put("name", "read").put("description", "read a file")
                .putObject("input_schema").put("type", "object");
        var chunks = new ArrayList<String>();
        var client = new OpenAI(base + "/gateway/v1///", "test-only", "local");
        var result = client.complete("rules", history, tools, chunks::add);
        assertEquals("Bearer test-only", auth.get());
        assertTrue(noDeepSeekKey.get());
        var body = captured.get();
        assertEquals("local", body.path("model").asText());
        assertTrue(body.path("stream").asBoolean());
        assertEquals("system", body.at("/messages/0/role").asText());
        assertEquals("rules", body.at("/messages/0/content").asText());
        assertEquals("question", body.at("/messages/1/content/0/text").asText());
        assertEquals("data:image/png;base64,YWJj", body.at("/messages/1/content/1/image_url/url").asText());
        assertEquals("function", body.at("/tools/0/type").asText());
        assertEquals("read", body.at("/tools/0/function/name").asText());
        assertEquals("object", body.at("/tools/0/function/parameters/type").asText());
        assertFalse(body.has("thinking"));
        assertEquals(List.of("测", "试"), chunks);
        assertEquals(1, result.size());
        assertEquals("测试", result.at("/0/text").asText());
    }

    @Test
    void correlatesInterleavedToolsAcrossRequests() throws Exception {
        var nextRequest = new AtomicReference<JsonNode>();
        var calls = new AtomicInteger();
        http.createContext("/v1/chat/completions", exchange -> {
            if (exchange.getRequestHeaders().containsKey("Authorization")) {
                send(exchange, 403, "unexpected key");
                return;
            }
            nextRequest.set(MAPPER.readTree(exchange.getRequestBody()));
            send(exchange, 200, calls.incrementAndGet() == 1 ? CALLS : TEXT + STOP);
        });
        var client = new OpenAI(base, null, null);
        ArrayNode blocks = client.complete(null, history, tools, text -> fail());
        assertEquals(OpenAI.DEFAULT_MODEL, nextRequest.get().path("model").asText());
        assertEquals(2, blocks.size());
        assertEquals("tool_use", blocks.at("/0/type").asText());
        assertEquals("a.txt", blocks.at("/0/input/file_path").asText());
        assertEquals("list", blocks.at("/1/name").asText());
        assertTrue(blocks.at("/1/input").isObject());
        assertTrue(blocks.at("/1/input").isEmpty());

        // Provider changes must not forward DeepSeek signatures or reorder the persisted log.
        blocks.insertObject(0).put("type", "thinking").put("thinking", "private").put("signature", "s1");
        history.addObject().put("role", "assistant").set("content", blocks);
        ArrayNode user = history.addObject().put("role", "user").putArray("content");
        user.addObject().put("type", "text").put("text", "followup");
        user.addObject().put("type", "tool_result").put("tool_use_id", "one").put("content", "result");
        user.addObject().put("type", "tool_result").put("tool_use_id", "two").put("is_error", true)
                .putArray("content").addObject().put("type", "text").put("text", "denied");
        ArrayNode saved = history.deepCopy();
        client.complete(null, history, tools, text -> {});
        assertEquals(saved, history);
        var wire = nextRequest.get().path("messages");
        assertFalse(wire.toString().contains("private"));
        assertFalse(wire.toString().contains("signature"));
        assertEquals("question", wire.at("/0/content").asText());
        assertEquals("assistant", wire.at("/1/role").asText());
        assertTrue(wire.at("/1/content").isNull());
        assertEquals("one", wire.at("/1/tool_calls/0/id").asText());
        assertEquals("{\"file_path\":\"a.txt\"}", wire.at("/1/tool_calls/0/function/arguments").asText());
        assertEquals("tool", wire.at("/2/role").asText());
        assertEquals("one", wire.at("/2/tool_call_id").asText());
        assertEquals("result", wire.at("/2/content").asText());
        assertEquals("two", wire.at("/3/tool_call_id").asText());
        assertEquals("Tool error: denied", wire.at("/3/content").asText());
        assertEquals("followup", wire.at("/4/content").asText());
    }

    @Test
    void supportsUtf8AndCrlfSplitAcrossNetworkChunks() throws Exception {
        String payload = "\ufeff" + (TEXT + STOP).replace("\n", "\r\n");
        var tinyReads = new ByteArrayInputStream(payload.getBytes(UTF_8)) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(1, len));
            }

            @Override public synchronized int available() { return 0; }
        };
        var output = new StringBuilder();
        new ChatStream(output::append).read(tinyReads, Duration.ofSeconds(1));
        assertEquals("测试", output.toString());

        var invalid = new ByteArrayInputStream(new byte[]{(byte) 0xff, '\n', '\n'});
        IOException badUtf8 = assertThrows(IOException.class, () ->
                new ChatStream(text -> fail()).read(invalid, Duration.ofSeconds(1)));
        assertTrue(badUtf8.getMessage().contains("MALFORMED_RESPONSE"));
    }

    @Test
    void rejectsRedirectAndMasksProviderErrors() {
        var calls = new AtomicInteger();
        http.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() == 1) {
                exchange.getResponseHeaders().set("Location", base + "/redirected");
                send(exchange, 307, "private-message");
            } else {
                send(exchange, 200, "data: {\"error\":{\"message\":\"private-message\"}}\n\n");
            }
        });
        var client = new OpenAI(base, "loopback-test", null);
        for (String expected : List.of("HTTP_307", "PROVIDER_ERROR")) {
            IOException error = assertThrows(IOException.class, () ->
                    client.complete("", history, tools, delta -> fail()));
            assertTrue(error.getMessage().contains(expected));
            assertFalse(error.getMessage().contains("private-message"));
            assertFalse(error.getMessage().contains("loopback-test"));
        }
        assertEquals(2, calls.get());
    }

    @Test
    void neverExecutesIncompleteOrAmbiguousCalls() {
        for (String input : List.of(
                CALLS.replace("[DONE]", ""),
                CALLS.replace("\"id\":\"two\"", "\"id\":\"one\""),
                CALLS.replace("\"index\":1", "\"index\":3"),
                CALLS.replace("tool_calls\"}", "stop\"}"),
                CALLS.replace("\"arguments\":\"}\"", "\"arguments\":\"}{}\""),
                TEXT + STOP.replace("stop", "length"), TEXT + STOP.replace("stop", "content_filter"),
                TEXT + STOP.replace("stop", "tool_calls"), TEXT + STOP.replace("stop", "unknown"),
                "data: [DONE]\n\n")) {
            assertThrows(IOException.class, () -> new ChatStream(t -> {}).read(
                    new ByteArrayInputStream(input.getBytes(UTF_8)), Duration.ofSeconds(1)), input);
        }
    }

    @Test
    void validatesHistoryAndCredentialsBeforeHttp() {
        assertThrows(IllegalArgumentException.class, () -> new OpenAI("https://user@example.com", null, null));
        assertThrows(IllegalArgumentException.class, () -> new OpenAI(base + "/?key=test", null, null));
        assertThrows(IllegalArgumentException.class, () -> new OpenAI("file:///tmp/root", null, null));
        var noKey = new OpenAI(null, null, null);
        assertTrue(assertThrows(IOException.class, () -> noKey.complete("", history, tools, text -> fail()))
                .getMessage().contains("MISSING_CREDENTIAL"));
        var invalid = new OpenAI(base, "never-print\n", null);
        assertFalse(assertThrows(IOException.class, () -> invalid.complete("", history, tools, text -> fail()))
                .getMessage().contains("never-print"));
        history.addObject().put("role", "user").putArray("content")
                .addObject().put("type", "tool_result").put("tool_use_id", "invalid").put("content", "bad");
        var client = new OpenAI(base, "", null);
        assertTrue(assertThrows(IOException.class, () -> client.complete("", history, tools, text -> fail()))
                .getMessage().contains("INVALID_REQUEST"));
    }

    @Test
    void retriesBeforeButNeverAfterPublishingText() throws Exception {
        var calls = new AtomicInteger();
        http.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            switch (calls.incrementAndGet()) {
                case 1 -> send(exchange, 503, "busy");
                case 2 -> send(exchange, 200, TEXT + STOP);
                default -> send(exchange, 200, TEXT);
            }
        });
        var client = new OpenAI(base, null, null);
        var output = new StringBuilder();
        client.complete("", history, tools, output::append);
        var failure = assertThrows(IOException.class, () -> client.complete("", history, tools, output::append));
        assertTrue(failure.getMessage().contains("STREAM_CLOSED"));
        assertEquals(3, calls.get());
        assertEquals("测试测试", output.toString());
    }

    @Test
    void interruptsAfterTheFirstDeltaEvenIfServerStalls() throws Exception {
        var chunk = new CountDownLatch(1);
        var close = new CountDownLatch(1);
        var failure = new AtomicReference<Exception>();
        http.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(TEXT.getBytes(UTF_8));
                exchange.getResponseBody().flush();
                close.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        var task = Thread.startVirtualThread(() -> {
            try {
                new OpenAI(base, null, null).complete("", history, tools, text -> chunk.countDown());
            } catch (Exception e) {
                failure.set(e);
            }
        });
        try {
            assertTrue(chunk.await(5, TimeUnit.SECONDS), "expected a delta before the response ended");
            task.interrupt();
            assertTrue(task.join(Duration.ofSeconds(3)));
            assertInstanceOf(InterruptedException.class, failure.get());
        } finally {
            close.countDown();
        }
    }
}
