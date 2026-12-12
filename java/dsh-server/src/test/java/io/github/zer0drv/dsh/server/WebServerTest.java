package io.github.zer0drv.dsh.server;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.net.http.HttpRequest.BodyPublishers.ofString;
import static java.net.http.HttpResponse.BodyHandlers.ofString;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class WebServerTest {
    @TempDir Path cwd;
    private WebServer server;
    private HttpClient client;
    private URI root;
    private String cookie;
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch interrupted = new CountDownLatch(1);

    private final Harness harness = new Harness() {
        final ArrayNode messages = MAPPER.createArrayNode();
        boolean archived;
        @Override public String create(Path cwd) { return "session-1"; }
        @Override public ArrayNode history(String id, Path cwd) { return messages; }
        @Override public ArrayNode list(Path cwd) {
            return archived ? MAPPER.createArrayNode() : MAPPER.createArrayNode().add("session-1");
        }
        @Override public ArrayNode archived(Path cwd) {
            return archived ? MAPPER.createArrayNode().add("session-1") : MAPPER.createArrayNode();
        }
        @Override public void archive(String id, Path cwd) { archived = true; }
        @Override public void restore(String id, Path cwd) { archived = false; }
        @Override public ObjectNode events(String id, Path cwd, long after, int limit) {
            var page = MAPPER.createObjectNode().put("next", after + limit);
            page.putArray("events").addObject().put("seq", after + 1);
            return page;
        }

        @Override
        public String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events) throws Exception {
            if ("wait".equals(prompt)) {
                started.countDown();
                try {
                    Thread.sleep(60_000);
                } finally {
                    interrupted.countDown();
                }
            }
            if ("fail".equals(prompt)) throw new IllegalArgumentException("private details");
            events.accept(MAPPER.createObjectNode().put("type", "text").put("text", "你好\n"));
            events.accept(MAPPER.createObjectNode().put("type", "text").put("text", "世界"));
            messages.addObject().put("role", "user").put("content", prompt);
            messages.addObject().put("role", "assistant").put("content", "你好\n世界");
            return "你好\n世界";
        }
    };

    @BeforeEach
    void boot() throws Exception {
        server = new WebServer(harness, cwd, 0, true);
        int port = server.start();
        root = URI.create("http://127.0.0.1:" + port + "/");
        client = HttpClient.newHttpClient();
        var exchange = client.send(HttpRequest.newBuilder(URI.create(server.launchUrl())).build(), ofString());
        assertEquals(303, exchange.statusCode());
        assertEquals("/", exchange.headers().firstValue("Location").orElseThrow());
        String header = exchange.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(header.contains("HttpOnly"));
        assertTrue(header.contains("SameSite=Strict"));
        cookie = header.split(";")[0];
    }

    @AfterEach
    void close() {
        server.close();
        client.close();
    }

    private HttpRequest.Builder route(String path) {
        return HttpRequest.newBuilder(root.resolve(path)).header("Cookie", cookie);
    }

    private HttpRequest post(String name, String json) {
        return route("/api/" + name).header("Content-Type", "application/json").POST(ofString(json)).build();
    }

    private HttpResponse<String> send(HttpRequest req) throws Exception {
        return client.send(req, ofString());
    }

    @Test
    void rejectsUntrustedAndUnauthenticatedRequests() throws Exception {
        assertEquals(401, send(HttpRequest.newBuilder(root).build()).statusCode());
        assertEquals(401, send(HttpRequest.newBuilder(root.resolve("api/sessions")).build()).statusCode());
        assertEquals(403, send(route("/api/sessions").header("Origin", "https://example.org").build()).statusCode());
        assertEquals(403, send(route("/").header("Sec-Fetch-Site", "cross-site").build()).statusCode());
        assertEquals(404, send(route("/unknown").build()).statusCode());
        assertEquals(415, send(route("/api/create").POST(ofString("{}")).build()).statusCode());
        assertEquals(400, send(post("prompt", "{")).statusCode());
        assertEquals(400, send(post("history", "{\"id\":\"../bad\"}")).statusCode());
        assertEquals(413, send(post("create", "x".repeat(262145))).statusCode());
    }

    @Test
    void servesPackagedUiAndStreamsUtf8Events() throws Exception {
        for (var path : new String[]{"/", "/chat.css", "/chat.js", "/mark.svg"}) {
            var page = send(route(path).build());
            assertEquals(200, page.statusCode(), path);
            assertFalse(page.body().isBlank());
        }
        var listing = MAPPER.readTree(send(route("/api/sessions").build()).body());
        assertTrue(listing.path("demo").asBoolean());
        assertEquals(cwd.toString(), listing.path("cwd").asText());
        var created = send(post("create", "{}"));
        assertEquals(201, created.statusCode());
        assertEquals("session-1", MAPPER.readTree(created.body()).path("id").asText());
        var result = send(post("prompt", "{\"id\":\"session-1\",\"prompt\":\"Hi\"}"));
        assertEquals(200, result.statusCode());
        var lines = result.body().lines().filter(s -> !s.isBlank()).toList();
        assertEquals(3, lines.size());
        assertEquals("你好\n", MAPPER.readTree(lines.getFirst()).path("text").asText());
        assertEquals("done", MAPPER.readTree(lines.getLast()).path("type").asText());
        var history = MAPPER.readTree(send(post("history", "{\"id\":\"session-1\"}")).body());
        assertEquals("你好\n世界", history.path(1).path("content").asText());
        var failure = send(post("prompt", "{\"id\":\"session-1\",\"prompt\":\"fail\"}"));
        assertFalse(failure.body().contains("private details"));
        assertEquals("error", MAPPER.readTree(failure.body()).path("type").asText());
    }

    @Test
    void restoresArchivedConversationsAndChecksExclusiveCursors() throws Exception {
        String session = "{\"id\":\"session-1\"}";
        assertEquals(200, send(post("archive", session)).statusCode());
        assertEquals("session-1", MAPPER.readTree(send(route("/api/archived").build()).body()).path(0).asText());
        assertEquals(200, send(post("restore", session)).statusCode());
        assertTrue(MAPPER.readTree(send(route("/api/archived").build()).body()).isEmpty());
        var page = send(post("events", "{\"id\":\"session-1\",\"after\":8,\"limit\":1}"));
        assertEquals(9, MAPPER.readTree(page.body()).at("/events/0/seq").asLong());
        assertEquals(400, send(post("events", "{\"id\":\"session-1\",\"after\":-2}")).statusCode());
        assertEquals(400, send(post("events", "{\"id\":\"session-1\",\"limit\":1001}")).statusCode());
        assertEquals(400, send(post("attach", session)).statusCode());
    }

    @Test
    void rejectsOverlappingTurnsAndInterruptsActiveRun() throws Exception {
        var prompt = post("prompt", "{\"id\":\"session-1\",\"prompt\":\"wait\"}");
        var first = client.sendAsync(prompt, ofString());
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(409, send(prompt).statusCode());
        assertEquals(409, send(post("archive", "{\"id\":\"session-1\"}")).statusCode());
        assertEquals(200, send(post("cancel", "{\"id\":\"session-1\"}")).statusCode());
        assertTrue(interrupted.await(3, TimeUnit.SECONDS));
        assertEquals("cancelled", MAPPER.readTree(first.get(4, TimeUnit.SECONDS).body()).path("type").asText());
    }
}
