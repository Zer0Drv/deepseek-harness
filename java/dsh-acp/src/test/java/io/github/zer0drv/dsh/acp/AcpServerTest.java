package io.github.zer0drv.dsh.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class AcpServerTest {
    @TempDir Path cwd;
    private final Harness runtime = new Harness() {
        public String create(Path cwd) { return "session-1"; }
        public ArrayNode list(Path cwd) {
            return MAPPER.createArrayNode().add(MAPPER.createObjectNode().put("id", "session-1"));
        }
        public ArrayNode history(String id, Path cwd) { return MAPPER.createArrayNode(); }
        public String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events) throws Exception {
            if ("wait".equals(prompt)) Thread.sleep(30_000);
            events.accept(MAPPER.createObjectNode().put("type", "text").put("text", prompt));
            return prompt;
        }
    };

    private List<JsonNode> serve(String frames) throws Exception {
        var out = new ByteArrayOutputStream();
        new AcpServer(runtime, cwd).serve(new ByteArrayInputStream(frames.getBytes(StandardCharsets.UTF_8)), out);
        List<JsonNode> result = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).lines().toList()) result.add(MAPPER.readTree(line));
        return result;
    }

    @Test
    void opensAndStreamsText() throws Exception {
        var frames = serve("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}
                {"jsonrpc":"2.0","id":2,"method":"session/new","params":{"mcpServers":[]}}
                {"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId":"session-1","prompt":[{"type":"text","text":"A"},{"type":"text","text":"B"}]}}
                """);
        assertEquals(1, frames.get(0).at("/result/protocolVersion").asInt());
        assertEquals("session-1", frames.get(1).at("/result/sessionId").asText());
        assertEquals("session/update", frames.get(2).get("method").asText());
        assertEquals("agent_message_chunk", frames.get(2).at("/params/update/sessionUpdate").asText());
        assertEquals("AB", frames.get(2).at("/params/update/content/text").asText());
        assertEquals("end_turn", frames.getLast().at("/result/stopReason").asText());
    }

    @Test
    void cancellationDrainsBeforeCloseAndAllowsResume() throws Exception {
        var frames = serve("""
                {"jsonrpc":"2.0","id":1,"method":"initialize"}
                {"jsonrpc":"2.0","id":2,"method":"session/new"}
                {"jsonrpc":"2.0","id":3,"method":"session/list"}
                {"jsonrpc":"2.0","id":4,"method":"session/prompt","params":{"sessionId":"session-1","prompt":[{"type":"text","text":"wait"}]}}
                {"jsonrpc":"2.0","method":"session/cancel","params":{"sessionId":"session-1"}}
                {"jsonrpc":"2.0","id":5,"method":"session/close","params":{"sessionId":"session-1"}}
                {"jsonrpc":"2.0","id":6,"method":"session/list"}
                {"jsonrpc":"2.0","id":7,"method":"session/resume","params":{"sessionId":"session-1"}}
                """);
        assertEquals(7, frames.size());
        assertTrue(frames.get(2).at("/result/sessions").isEmpty());
        assertEquals("cancelled", frames.get(3).at("/result/stopReason").asText());
        assertEquals(5, frames.get(4).get("id").asInt());
        assertEquals("session-1", frames.get(5).at("/result/sessions/0/sessionId").asText());
        assertTrue(frames.get(6).at("/result/configOptions").isArray());
    }

    @Test
    void rejectsDifferentWorkspaceAndMissingSession() throws Exception {
        var frames = serve("""
                {"jsonrpc":"2.0","id":1,"method":"initialize"}
                {"jsonrpc":"2.0","id":2,"method":"session/new","params":{"cwd":".."}}
                {"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId":"unknown","prompt":[]}}
                """);
        assertEquals(-32602, frames.get(1).at("/error/code").asInt());
        assertEquals(-32602, frames.get(2).at("/error/code").asInt());
    }
}
