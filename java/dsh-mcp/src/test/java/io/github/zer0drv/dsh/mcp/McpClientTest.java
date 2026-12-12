package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.stream.Collectors;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class McpClientTest {
    @TempDir Path cwd;

    private static List<String> command(String mode) {
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String paths = Arrays.stream(cp.split(File.pathSeparator))
                .map(entry -> Path.of(entry).toAbsolutePath().toString()).collect(Collectors.joining(File.pathSeparator));
        String java = ProcessHandle.current().info().command().orElseThrow();
        return List.of(java, "-cp", paths, Server.class.getName(), mode);
    }

    @Test
    void namesMatchUpstreamIncludingLossyNormalization() {
        assertEquals("mcp__srv__admin_reset_3b185f786768", McpClient.publicName("srv", "admin.reset"));
        assertEquals("mcp__srv__admin_reset", McpClient.publicName("srv", "admin_reset"));
        assertEquals(64, McpClient.publicName("srv", "long".repeat(100)).length());
    }

    @Test
    void handshakePingPaginationWireNameResultAndShutdown() throws Exception {
        var client = new McpClient("srv", command("echo"), cwd);
        try (client) {
            assertEquals(2, client.tools().size());
            var first = client.tools().getFirst();
            assertEquals("mcp__srv__admin_reset_3b185f786768", first.name());
            assertEquals("object", first.schema().path("type").textValue());
            assertEquals("admin.reset\n你好", first.execute(MAPPER.createObjectNode().put("value", "你好")));
            var failure = assertThrows(IOException.class,
                    () -> client.tools().getLast().execute(MAPPER.createObjectNode()));
            assertTrue(failure.getMessage().contains("operation rejected"));
        }
        assertTrue(Files.exists(cwd.resolve("disposed")));
        assertThrows(IOException.class, () -> client.tools().getFirst().execute(MAPPER.createObjectNode()));
    }

    @Test
    void repeatedCursorRejectsWholeList() {
        var failure = assertThrows(IOException.class, () -> new McpClient(command("loop"), cwd));
        assertTrue(failure.getMessage().contains("cursor"));
    }

    @Test
    void processLostDuringCallFailsPromptly() throws Exception {
        try (var client = new McpClient(command("exit"), cwd)) {
            assertThrows(IOException.class, () -> client.tools().getFirst().execute(MAPPER.createObjectNode()));
        }
    }

    @Test
    void interruptedCallNotifiesPeerAndTransportStaysUsable() throws Exception {
        try (var client = new McpClient(command("cancel"), cwd)) {
            var tool = client.tools().getFirst();
            var call = new FutureTask<>(() -> tool.execute(MAPPER.createObjectNode().put("value", "hold")));
            var thread = Thread.startVirtualThread(call);
            while (!Files.exists(cwd.resolve("started")) && !call.isDone()) Thread.sleep(10);
            thread.interrupt();
            var failure = assertThrows(ExecutionException.class, call::get);
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertEquals("admin.reset\nnext", tool.execute(MAPPER.createObjectNode().put("value", "next")));
        }
    }

    @Test
    void silentServerTimesOutAndCloses() throws Exception {
        try (var transport = new StdioTransport(command("stall"), cwd)) {
            var failure = assertThrows(IOException.class,
                    () -> transport.request("ping", MAPPER.createObjectNode(), Duration.ofMillis(350)));
            assertTrue(failure.getMessage().contains("timed out"));
            assertThrows(IOException.class, () -> transport.notify("notifications/initialized", MAPPER.createObjectNode()));
        }
    }

    /** Tiny independent peer process. Any protocol violation closes the pipe. */
    public static final class Server {
        public static void main(String[] args) throws Exception {
            if (args[0].equals("stall")) {
                Thread.sleep(60_000);
                return;
            }
            if (System.getenv("DEEPSEEK_API_KEY") != null || System.getenv("GH_TOKEN") != null) return;
            var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            var writer = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
            boolean initialized = false;
            boolean pong = false;
            long holdingId = -1;
            for (String line; (line = reader.readLine()) != null; ) {
                var message = MAPPER.readTree(line);
                if (message.path("id").asText().equals("probe")) {
                    pong = message.has("result");
                    continue;
                }
                var params = message.path("params");
                ObjectNode reply = MAPPER.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", message.get("id"));
                var result = reply.putObject("result");
                switch (message.path("method").asText()) {
                    case "initialize" -> {
                        writer.println("{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"id\":\"probe\"}");
                        result.put("protocolVersion", "2025-03-26");
                        result.putObject("serverInfo").put("name", "remote").put("version", "1");
                        result.putObject("capabilities").putObject("tools");
                    }
                    case "notifications/initialized" -> {
                        initialized = true;
                        continue;
                    }
                    case "tools/list" -> {
                        if (!initialized || !pong) return;
                        boolean first = !params.has("cursor");
                        var tool = result.putArray("tools").addObject();
                        tool.put("name", first ? "admin.reset" : "reject");
                        tool.putObject("inputSchema").put("type", "object");
                        if (first || args[0].equals("loop")) result.put("nextCursor", "next");
                    }
                    case "notifications/cancelled" -> {
                        if (params.path("requestId").asLong() != holdingId) return;
                        holdingId = -1;
                        continue;
                    }
                    case "tools/call" -> {
                        if (holdingId != -1) return;
                        if (args[0].equals("cancel") && params.at("/arguments/value").asText().equals("hold")) {
                            holdingId = message.path("id").asLong();
                            Files.createFile(Path.of("started"));
                            continue;
                        }
                        if (args[0].equals("exit")) return;
                        var blocks = result.putArray("content");
                        String name = params.path("name").asText();
                        if ("reject".equals(name)) {
                            result.put("isError", true);
                            blocks.addObject().put("type", "text").put("text", "operation rejected");
                        } else {
                            blocks.addObject().put("type", "text").put("text", name);
                            blocks.addObject().put("type", "text").set("text", params.at("/arguments/value"));
                        }
                    }
                    default -> { return; }
                }
                writer.println(reply);
            }
            Files.createFile(Path.of("disposed"));
        }
    }
}
