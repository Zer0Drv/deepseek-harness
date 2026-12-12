package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class SessionsTest {
    @TempDir Path cwd;

    private Sessions store() {
        return new Sessions(cwd.resolve("data with 空格"));
    }

    private ArrayNode turn(String text) {
        var messages = MAPPER.createArrayNode();
        messages.addObject().put("role", "user").putArray("content")
                .addObject().put("type", "text").put("text", text);
        messages.addObject().put("role", "assistant").putArray("content")
                .addObject().put("type", "text").put("text", "done");
        return messages;
    }

    private ArrayNode toolTurn() throws IOException {
        return MAPPER.readValue("""
                [
                  {"role":"user","content":[{"type":"text","text":"Check files"}]},
                  {"role":"assistant","content":[
                    {"type":"tool_use","id":"c1","name":"ls","input":{}},
                    {"type":"tool_use","id":"c2","name":"read","input":{"path":"bad"}}
                  ]},
                  {"role":"user","content":[
                    {"type":"tool_result","tool_use_id":"c1","content":[{"type":"text","text":"1 item"}],"is_error":false},
                    {"type":"tool_result","tool_use_id":"c2","content":[{"type":"text","text":"Not found"}],"is_error":true}
                  ]},
                  {"role":"assistant","content":[{"type":"text","text":"Missing file"}]}
                ]
                """, ArrayNode.class);
    }

    @Test void persistsAcrossInstancesAndRejectsInvalidWorkspace() throws Exception {
        String id = store().create("sdk-1", cwd);
        Path other = Files.createDirectory(cwd.resolve("another"));
        assertTrue(store().history(id, cwd).isEmpty());
        store().append(id, cwd.resolve("."), turn("Hello\n World"));
        store().append(id, cwd, turn("again"));
        assertEquals(4, store().history(id, cwd).size());
        var row = store().list(cwd).get(0);
        assertEquals(id, row.get("id").textValue());
        assertEquals("Hello World", row.get("title").textValue());
        assertEquals(cwd.toRealPath().toString(), row.get("cwd").textValue());
        assertTrue(row.get("updatedAt").asLong() > 0);
        assertTrue(store().list(other).isEmpty());
        assertThrows(IOException.class, () -> store().history(id, other));
        assertThrows(IOException.class, () -> store().append(id, other, turn("no")));
        assertThrows(IOException.class, () -> store().history("missing", cwd));
        assertThrows(IOException.class, () -> store().create("../bad", cwd));
        assertThrows(IOException.class, () -> store().create(id, cwd));
        assertThrows(IOException.class, () -> store().append(id, cwd, MAPPER.createArrayNode().add("invalid")));
        assertEquals(4, store().history(id, cwd).size());
    }

    @Test void concurrentAppendsAreWholeTurns() throws Exception {
        String id = store().create(cwd);
        try (var executor = Executors.newFixedThreadPool(4)) {
            List<Callable<Void>> writes = IntStream.range(0, 12).mapToObj(i -> (Callable<Void>) () -> {
                store().append(id, cwd, turn("input " + i));
                return null;
            }).toList();
            for (var task : executor.invokeAll(writes)) task.get();
        }
        var history = store().history(id, cwd);
        assertEquals(24, history.size());
        for (int i = 0; i < history.size(); i++) {
            assertEquals(i % 2 == 0 ? "user" : "assistant", history.get(i).get("role").textValue());
        }
    }

    @Test void roundTripsV4PlaintextAndChecksummedFrames() throws Exception {
        String id = store().create(cwd);
        store().append(id, cwd, turn("First"));
        store().append(id, cwd, toolTurn());
        for (String suffix : List.of(".jsonl", ".jsonl.zstd", ".zst")) {
            Path export = cwd.resolve("session.v4" + suffix);
            store().exportLog(id, cwd, export);
            byte[] bytes = Files.readAllBytes(export);
            if (suffix.equals(".jsonl")) {
                var lines = Files.readAllLines(export);
                assertEquals(4, MAPPER.readTree(lines.getFirst()).path("version").intValue());
                for (int seqIndex = 0; seqIndex < lines.size() - 1; seqIndex++) {
                    var event = MAPPER.readTree(lines.get(seqIndex + 1));
                    assertEquals(seqIndex, event.path("seq").asInt(-1));
                    assertTrue(event.path("time").asLong() > 0);
                    if (!event.path("type").asText().equals("tool/result")) continue;
                    int seq = event.at("/sourceEventSeqs/0").intValue();
                    var call = MAPPER.readTree(lines.get(seq + 1));
                    assertEquals("tool/call", call.path("type").asText());
                    assertEquals(call.at("/data/callId"), event.at("/data/message/toolCallId"));
                }
            } else {
                assertEquals(0x28, bytes[0]);
            }
            String imported = store().importLog(export, cwd);
            Path original = cwd.resolve("original" + suffix);
            store().exportOriginal(imported, cwd, original);
            assertArrayEquals(bytes, Files.readAllBytes(original));
            assertNotEquals(id, imported);
            assertEquals(store().history(id, cwd), store().history(imported, cwd));
            assertThrows(IOException.class, () -> store().exportLog(id, cwd, export));
            assertArrayEquals(bytes, Files.readAllBytes(export));
        }
    }

    @Test void corruptAndIncompleteInputsNeverCreatePartialSessions() throws Exception {
        String id = store().create(cwd);
        store().append(id, cwd, turn("first"));
        Path compressed = cwd.resolve("session.v4.jsonl.zstd");
        store().exportLog(id, cwd, compressed);
        byte[] corrupt = Files.readAllBytes(compressed);
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(compressed, corrupt);
        assertThrows(IOException.class, () -> store().importLog(compressed, cwd));
        var plain = cwd.resolve("session.v4.jsonl");
        store().exportLog(id, cwd, plain);
        String text = Files.readString(plain);
        Files.writeString(plain, text.substring(0, text.lastIndexOf("{\"type\":\"turn/end\"")));
        assertThrows(IOException.class, () -> store().importLog(plain, cwd));
        Files.writeString(plain, text.replace("\"version\":4", "\"version\":5"));
        assertThrows(IOException.class, () -> store().importLog(plain, cwd));
        assertEquals(1, store().list(cwd).size());
    }

    @Test void importsV3LegacyToolResultAndSkipsAttemptsAndRuntimePolicy() throws Exception {
        Path file = cwd.resolve("session.v3.jsonl");
        Files.writeString(file, """
                {"type":"session","version":3,"id":"external"}
                {"type":"turn/start","data":{"turn":1}}
                {"type":"user/message","data":{"source":{"kind":"runtime-context"},"content":[]}}
                {"type":"assistant/attempt","data":{"stream":[]}}
                {"type":"assistant/message","data":{"message":{"content":[{"type":"tool-call","name":"ls","id":"a","arguments":"{}"}]}}}
                {"type":"tool/result","data":{"message":{"role":"user","content":[{"type":"tool-result","toolCallId":"a","content":[]}]}}}
                {"type":"turn/end","data":{"turn":1}}
                """);
        String id = store().importLog(file, cwd);
        var messages = store().history(id, cwd);
        assertEquals(2, messages.size());
        assertEquals("a", messages.at("/1/content/0/tool_use_id").textValue());
    }

    /** Optional parity checks read an external upstream checkout without copying it into this repository. */
    @TestFactory Stream<DynamicTest> upstreamFixtures() throws IOException {
        String upstream = System.getenv("DSH_UPSTREAM");
        if (upstream == null || upstream.isBlank()) return Stream.empty();
        Path root = Path.of(upstream, "snapshots", "session");
        try (var paths = Files.walk(root, 2)) {
            var fixtures = paths.filter(p -> p.getFileName().toString().matches("session([.][0-9]+)?([.]v[1-4])?[.]jsonl"))
                    .sorted().toList();
            assertEquals(407, fixtures.size(), "Review baseline changes to the upper-level session samples");
            assertEquals(161, fixtures.stream().filter(f -> f.endsWith("session.v4.jsonl")).count());
            return fixtures.stream().map(file -> DynamicTest.dynamicTest(root.relativize(file).toString(),
                    () -> checkFixture(file)));
        }
    }

    private void checkFixture(Path fixture) throws IOException {
        String id = store().importLog(fixture, cwd);
        var messages = store().history(id, cwd);
        assertEquals(messages, store().replay(id, cwd));
        Path original = cwd.resolve(id + ".original");
        store().exportOriginal(id, cwd, original);
        assertArrayEquals(Files.readAllBytes(fixture), Files.readAllBytes(original));
        if (fixture.toString().endsWith(".v4.jsonl")) {
            var source = Files.readAllLines(fixture);
            var journal = store().events(id, cwd, -1, 1000);
            assertFalse(journal.get("hasMore").asBoolean());
            var entries = journal.path("events");
            assertEquals(source.size() - 1, entries.size());
            for (int i = 0; i < entries.size(); ++i) {
                var stored = entries.get(i);
                assertEquals(i, stored.get("seq").intValue());
                var expected = MAPPER.readTree(source.get(i + 1));
                expected.properties().forEach(e -> assertEquals(e.getValue(), stored.get(e.getKey())));
            }
        }
        int expectedAssistants = 0;
        int expectedResults = 0;
        for (String line : Files.readAllLines(fixture)) {
            String type = MAPPER.readTree(line).path("type").asText();
            if ("assistant/message".equals(type)) expectedAssistants++;
            if ("tool/result".equals(type)) expectedResults++;
        }
        int assistants = 0;
        int results = 0;
        for (var message : messages) {
            if ("assistant".equals(message.get("role").asText())) assistants++;
            for (var block : message.get("content")) {
                if ("tool_result".equals(block.get("type").asText())) results++;
            }
        }
        assertEquals(expectedAssistants, assistants);
        assertEquals(expectedResults, results);
        var scenario = fixture.getParent().getFileName().toString();
        if (scenario.equals("tool-call-turn") || scenario.equals("text-turn")) {
            boolean tool = scenario.equals("tool-call-turn");
            assertEquals(tool ? 4 : 2, messages.size());
            var last = messages.get(messages.size() - 1);
            assertEquals(tool ? "DONE" : "PONG", last.at("/content/1/text").textValue());
            if (tool) {
                assertEquals(messages.at("/1/content/1/id"), messages.at("/2/content/0/tool_use_id"));
                assertEquals("SNAPSHOT_OK\n", messages.at("/2/content/0/content/0/text").textValue());
            }
        }
        Path roundTrip = cwd.resolve(id + ".v4.jsonl.zstd");
        store().exportLog(id, cwd, roundTrip);
        assertEquals(messages, store().history(store().importLog(roundTrip, cwd), cwd));
    }
}
