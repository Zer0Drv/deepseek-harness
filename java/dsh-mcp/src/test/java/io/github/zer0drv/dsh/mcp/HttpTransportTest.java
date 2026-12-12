package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class HttpTransportTest {
    private HttpServer server;
    private URI endpoint;
    private final CountDownLatch stall = new CountDownLatch(1);
    private volatile boolean deleted;
    private volatile boolean malformed;
    private volatile boolean resourcesOnly;
    private volatile boolean redirectFollowed;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::serve);
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/wrong");
                exchange.sendResponseHeaders(307, -1);
            }
        });
        server.createContext("/wrong", exchange -> {
            redirectFollowed = true;
            exchange.close();
        });
        server.createContext("/stall", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().flush();
                stall.await(6, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
    }

    @AfterEach
    void stop() {
        stall.countDown();
        server.stop(0);
    }

    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            if (exchange.getRequestMethod().equals("DELETE")) {
                deleted = "fixture".equals(headers.getFirst("Mcp-Session-Id"));
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            var message = MAPPER.readTree(exchange.getRequestBody());
            String method = message.path("method").asText();
            if (!"initialize".equals(method) && (!"fixture".equals(headers.getFirst("Mcp-Session-Id"))
                    || !"2025-06-18".equals(headers.getFirst("MCP-Protocol-Version")))) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            ObjectNode result = MAPPER.createObjectNode();
            var params = message.get("params");
            switch (method) {
                case "initialize" -> {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "fixture");
                    result.put("protocolVersion", "2025-06-18");
                    var capabilities = result.putObject("capabilities");
                    if (!resourcesOnly) capabilities.putObject("tools");
                    capabilities.putObject("resources");
                }
                case "notifications/initialized" -> {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                case "tools/list" -> {
                    if (!malformed) result.putArray("tools").addObject().put("name", "echo")
                            .putObject("inputSchema").put("type", "object");
                }
                case "tools/call" -> result.putArray("content").addObject().put("type", "text")
                        .set("text", params.at("/arguments/message"));
                case "resources/list" -> {
                    result.putArray("resources").addObject().put("uri",
                            params.has("cursor") ? "fixture://second" : "fixture://first");
                    if (!params.has("cursor")) result.put("nextCursor", "next");
                }
                case "resources/templates/list" -> result.putArray("resourceTemplates").addObject()
                        .put("uriTemplate", "fixture://{key}");
                case "resources/read" -> result.putArray("contents").addObject()
                        .put("text", "A resource").set("uri", params.get("uri"));
                default -> {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
            }
            ObjectNode frame = MAPPER.createObjectNode().put("jsonrpc", "2.0");
            frame.set("result", result);
            frame.set("id", message.get("id"));
            byte[] data = MAPPER.writeValueAsBytes(frame);
            var type = "application/json; charset=UTF-8";
            if ("tools/call".equals(method)) {
                type = "text/event-stream";
                data = (": keep-alive\r\n\r\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n"
                        + "event: message\r\ndata: " + frame + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        }
    }

    @Test
    void negotiateStreamRefreshRetainOnFailureAndTerminate() throws Exception {
        try (var client = new McpClient(endpoint)) {
            var tool = find(client, "mcp__remote__echo");
            assertEquals("中文", tool.execute(MAPPER.createObjectNode().put("message", "中文")));
            malformed = true;
            assertThrows(IOException.class, client::refresh);
            assertSame(tool, find(client, "mcp__remote__echo"));
        }
        assertTrue(deleted);
    }

    @Test
    void resourceOnlyServerPreservesCursorAndExplicitNamespace() throws Exception {
        resourcesOnly = true;
        try (var client = new McpClient("demo", endpoint)) {
            assertEquals(3, client.tools().size());
            var list = find(client, "list_mcp_resources");
            var args = MAPPER.createObjectNode().put("server", "demo");
            var cursor = MAPPER.readTree(list.execute(args)).path("nextCursor").asText();
            assertEquals("next", cursor);
            var second = MAPPER.readTree(list.execute(args.deepCopy().put("cursor", cursor)));
            assertEquals("fixture://second", second.at("/resources/0/uri").asText());
            var templates = MAPPER.readTree(find(client, "list_mcp_resource_templates").execute(args));
            assertEquals("fixture://{key}", templates.at("/resourceTemplates/0/uriTemplate").asText());
            var read = find(client, "read_mcp_resource");
            assertThrows(IllegalArgumentException.class, () -> read.execute(args));
            var contents = MAPPER.readTree(read.execute(args.put("uri", "fixture://second")));
            assertEquals("A resource", contents.at("/contents/0/text").asText());
            assertEquals("fixture://second", contents.at("/contents/0/uri").asText());
            assertThrows(IllegalArgumentException.class, () -> read.execute(args.put("server", "other")));
        }
    }

    @Test
    void refusesRedirectsAndUnsafeUris() {
        assertThrows(IllegalArgumentException.class, () -> new McpClient(URI.create("http://example.org/")));
        assertThrows(IllegalArgumentException.class, () -> new McpClient(URI.create("https://user@example.org/")));
        assertThrows(IllegalArgumentException.class, () -> new McpClient(URI.create("https://example.org/?key=test")));
        assertThrows(IOException.class, () -> new McpClient(endpoint.resolve("/redirect")));
        assertFalse(redirectFollowed);
    }

    @Test
    void timeoutIncludesBodyConsumption() throws Exception {
        try (var transport = new HttpTransport(endpoint.resolve("/stall"))) {
            var error = assertThrows(IOException.class, () ->
                    transport.request("ping", MAPPER.createObjectNode(), Duration.ofMillis(500)));
            assertTrue(error.getMessage().contains("timed out"));
        }
    }

    private static Tool find(McpClient client, String name) {
        return client.tools().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }
}
