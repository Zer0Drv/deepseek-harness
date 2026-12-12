package io.github.zer0drv.dsh.sdk;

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
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class SdkServerTest {
    @TempDir Path cwd;
    private final List<String> prompts = new ArrayList<>();
    private final Harness runtime = new Harness() {
        public String create(Path cwd) { return "created"; }
        public ArrayNode list(Path cwd) { return MAPPER.createArrayNode(); }
        public ArrayNode history(String id, Path cwd) {
            if (!id.equals("created")) throw new IllegalArgumentException("Unknown session");
            return MAPPER.createArrayNode();
        }
        @Override public int turnCount(String id, Path cwd) throws Exception {
            if (id.equals("after-failure")) return 2;
            return Harness.super.turnCount(id, cwd);
        }
        public String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events) {
            prompts.add(prompt);
            if ("fail".equals(prompt)) throw new IllegalStateException("Sensitive details");
            events.accept(MAPPER.createObjectNode().put("type", "text").put("text", prompt));
            return "answer " + prompt;
        }
    };

    private List<JsonNode> serve(String frames) throws Exception {
        var out = new ByteArrayOutputStream();
        new SdkServer(runtime, cwd).serve(new ByteArrayInputStream(frames.getBytes(StandardCharsets.UTF_8)), out);
        List<JsonNode> result = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).lines().toList()) result.add(MAPPER.readTree(line));
        return result;
    }

    private static JsonNode response(List<JsonNode> frames, int id) {
        return frames.stream().filter(n -> n.path("id").asInt(-1) == id).findFirst().orElseThrow();
    }

    @Test
    void queryReceiptMatchesInboxAndWaitFollowsIdle() throws Exception {
        var frames = serve("""
                invalid
                {"jsonrpc":"2.0","id":1,"method":"initialize"}
                {"jsonrpc":"2.0","id":2,"method":"session/query","params":{"sessionId":"test","contentBlocks":[{"type":"text","text":"你好"}]}}
                {"jsonrpc":"2.0","id":3,"method":"session/wait","params":{"sessionId":"test"}}
                {"jsonrpc":"2.0","id":4,"method":"shutdown"}
                """);
        assertEquals("deepseek-harness-sdk-runtime", response(frames, 1).at("/result/serverInfo/name").asText());
        var receipt = response(frames, 2).path("result");
        assertEquals("prompt", receipt.path("kind").asText());
        assertFalse(receipt.path("messageId").asText().isBlank());
        var events = frames.stream().filter(n -> "session.event".equals(n.path("method").asText()))
                .map(n -> n.at("/params/event")).toList();
        assertEquals("agent/inbox/spliced", events.getFirst().path("type").asText());
        assertEquals(receipt.get("messageId"), events.getFirst().at("/data/inserted/0/id"));
        assertEquals("answer 你好", events.stream().filter(e -> "assistant/message".equals(e.path("type").asText()))
                .findFirst().orElseThrow().at("/data/message/content/0/text").asText());
        assertEquals("completed", events.getLast().at("/data/reason/kind").asText());
        assertEquals("idle", frames.get(frames.indexOf(response(frames, 3)) - 1).at("/params/status").asText());
        assertEquals(response(frames, 4), frames.getLast());
    }

    @Test
    void resumeUsesTheDurableAttemptCountEvenWhenMessagesWereRolledBack() throws Exception {
        var frames = serve("""
                {"jsonrpc":"2.0","id":1,"method":"initialize"}
                {"jsonrpc":"2.0","id":2,"method":"session/resume","params":{"sessionId":"after-failure"}}
                {"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId":"after-failure","contentBlocks":[{"type":"text","text":"retry"}]}}
                {"jsonrpc":"2.0","id":4,"method":"session/wait","params":{"sessionId":"after-failure"}}
                {"jsonrpc":"2.0","id":5,"method":"shutdown"}
                """);
        assertTrue(response(frames, 2).has("result"));
        var turns = frames.stream().map(n -> n.at("/params/event"))
                .filter(e -> e.path("type").asText().startsWith("turn/"))
                .map(e -> e.at("/data/turn").asInt()).toList();
        assertEquals(List.of(3, 3), turns);
        assertEquals(List.of("retry"), prompts);
    }

    @Test
    void rejectsBadInputsAndDoesNotLeakErrors() throws Exception {
        var frames = serve("""
                {"jsonrpc":"2.0","id":1,"method":"session/prompt"}
                {"jsonrpc":"2.0","id":2,"method":"initialize"}
                {"jsonrpc":"2.0","id":3,"method":"session/prompt","params":{"sessionId":"a","contentBlocks":[{"type":"image"}]}}
                {"jsonrpc":"2.0","id":4,"method":"session/wait","params":{"sessionId":"a"}}
                {"jsonrpc":"2.0","id":5,"method":"unavailable"}
                {"jsonrpc":"2.0","id":6,"method":"session/resume","params":{"sessionId":"created"}}
                {"jsonrpc":"2.0","id":7,"method":"session/prompt","params":{"sessionId":"created","contentBlocks":[{"type":"text","text":"fail"}]}}
                {"jsonrpc":"2.0","id":8,"method":"session/wait","params":{"sessionId":"created"}}
                """);
        assertEquals(-32002, response(frames, 1).at("/error/code").asInt());
        assertEquals(-32602, response(frames, 3).at("/error/code").asInt());
        assertEquals(-32602, response(frames, 4).at("/error/code").asInt());
        assertEquals(-32601, response(frames, 5).at("/error/code").asInt());
        assertEquals(-32603, response(frames, 8).at("/error/code").asInt());
        assertFalse(frames.toString().contains("Sensitive details"));
        assertEquals(List.of("fail"), prompts);
    }

    @Test
    void javaSdkSupportsAsyncRunAndResume() throws Exception {
        try (var client = new HarnessSdk(runtime, cwd)) {
            var session = client.create();
            assertEquals("answer 1", session.run("1"));
            var next = client.resume(session.id());
            assertEquals("answer 2", next.runAsync("2", e -> {}).get(2, TimeUnit.SECONDS));
            assertEquals(List.of("1", "2"), prompts);
            assertThrows(IllegalArgumentException.class, () -> client.resume("missing"));
        }
    }
}
