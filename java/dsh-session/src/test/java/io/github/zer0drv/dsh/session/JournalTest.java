package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.stream.IntStream;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class JournalTest {
    @TempDir Path cwd;

    private Sessions store() {
        return new Sessions(cwd);
    }

    private Connection open() throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:" + cwd.resolve("java-sessions.sqlite").toUri().toASCIIString());
    }

    private ArrayNode toolTurn() throws Exception {
        return MAPPER.readValue("""
                [
                  {"role":"user","content":"Show lines"},
                  {"role":"assistant","content":[
                    {"type":"thinking","thinking":"Read a file","signature":"signature-1"},
                    {"type":"tool_use","id":"read-1","name":"read","input":{"file_path":"file.txt"}}
                  ]},
                  {"role":"user","content":[{"type":"tool_result","tool_use_id":"read-1","content":"abc","is_error":false}]},
                  {"role":"assistant","content":[{"type":"text","text":"done"}]}
                ]
                """, ArrayNode.class);
    }

    @Test void cursorReadAcrossTurnsAndReopeningKeepsStableIdentity() throws Exception {
        String id = store().create(cwd);
        var empty = store().events(id, cwd, -1, 1);
        assertEquals(-1, empty.get("next").longValue());
        assertFalse(empty.get("hasMore").asBoolean());
        store().append(id, cwd, toolTurn());
        var first = store().events(id, cwd, -1, 3);
        assertTrue(first.get("hasMore").asBoolean());
        assertEquals(2, first.get("next").longValue());
        store().append(id, cwd, toolTurn());
        assertEquals(first, store().events(id, cwd, -1, 3));
        var all = MAPPER.createArrayNode();
        long cursor = -1;
        while (true) {
            var page = store().events(id, cwd, cursor, 4);
            all.addAll((ArrayNode) page.path("events"));
            cursor = page.get("next").asLong();
            if (!page.get("hasMore").asBoolean()) break;
        }
        assertEquals(22, all.size());
        IntStream.range(0, all.size()).forEach(i -> assertEquals(i, all.get(i).get("seq").intValue()));
        assertEquals("tool/result", all.at("/16/type").textValue());
        assertEquals(15, all.at("/16/sourceEventSeqs/0").intValue());
        assertEquals("read-1", all.at("/16/data/message/toolCallId").textValue());
        assertEquals(2, all.at("/21/data/turn").intValue());
        assertEquals(toolTurn().addAll(toolTurn()), store().replay(id, cwd));
        assertEquals(21, store().events(id, cwd, cursor, 3).get("next").longValue());
        assertThrows(IOException.class, () -> store().events(id, cwd, -2, 4));
        assertThrows(IOException.class, () -> store().events(id, cwd, -1, 1001));
        assertThrows(IOException.class, () -> store().events("missing", cwd, -1, 10));
    }

    @Test void failureAndCancellationOnlyAddJournalEvents() throws Exception {
        String id = store().create(cwd);
        store().recordFailure(id, cwd, false);
        store().recordFailure(id, cwd, true);
        store().append(id, cwd, toolTurn());
        var events = store().events(id, cwd, -1, 5).path("events");
        assertEquals("error", events.at("/1/data/reason/kind").textValue());
        assertEquals("aborted", events.at("/3/data/reason/kind").textValue());
        assertEquals(3, events.at("/4/data/turn").intValue());
        assertEquals(toolTurn(), store().replay(id, cwd));
        assertEquals(toolTurn(), store().history(id, cwd));
    }

    @Test void searchIndexesOnlyVisibleTextAndStatsIncludeFailures() throws Exception {
        String id = store().create(cwd);
        var turn = toolTurn();
        ((com.fasterxml.jackson.databind.node.ObjectNode) turn.at("/2/content/0")).put("is_error", true);
        store().append(id, cwd, turn);
        store().recordFailure(id, cwd, false);
        store().recordFailure(id, cwd, true);
        assertEquals("Show lines", store().search(cwd, "LINES", 1).at("/0/snippet").asText());
        assertTrue(store().search(cwd, "Read a file", 5).isEmpty());
        assertTrue(store().search(cwd, "file.txt", 5).isEmpty());
        assertTrue(store().search(cwd, "abc", 5).isEmpty());
        assertEquals(id, store().search(cwd, "do", 1).at("/0/id").asText());
        assertTrue(store().search(cwd, "OR *", 1).isEmpty());
        assertTrue(store().search(Files.createDirectory(cwd.resolve("other")), "done", 1).isEmpty());
        var stats = store().stats(id, cwd);
        assertEquals(3, stats.path("turns").asInt());
        assertEquals(15, stats.path("events").asInt());
        assertEquals(1, stats.path("toolCalls").asInt());
        assertEquals(1, stats.path("toolErrors").asInt());
        assertEquals(1, stats.path("failures").asInt());
        assertEquals(1, stats.path("aborted").asInt());
        store().archive(id, cwd);
        assertTrue(store().stats(id, cwd).path("archived").asBoolean());
        assertTrue(store().search(cwd, "done", 1).isEmpty());
        store().restore(id, cwd);
        assertEquals(id, store().search(cwd, "don", 1).at("/0/id").asText());
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        try {
            new Sessions(dir).archive(args[1], dir);
        } catch (IOException busy) {
            if (busy.getMessage().contains("already in progress")) return;
            throw busy;
        }
        throw new AssertionError("A different process archived the active session");
    }

    @Test void anotherJvmCannotArchiveDuringATurn() throws Exception {
        String id = store().create(cwd);
        try (var lease = store().claim(id, cwd)) {
            assertThrows(IOException.class, () -> store().archive(id, cwd));
            String bin = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", bin).toString(),
                    "-cp", System.getProperty("java.class.path"), JournalTest.class.getName(),
                    cwd.toString(), id).inheritIO().start();
            try {
                assertTrue(child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
            store().append(id, cwd, toolTurn());
        }
        store().archive(id, cwd);
        assertEquals(toolTurn(), store().replay(id, cwd));
    }

    @Test void archiveIsIdempotentAndWorkspaceBound() throws Exception {
        String id = store().create(cwd);
        store().append(id, cwd, toolTurn());
        Path elsewhere = Files.createDirectory(cwd.resolve("other"));
        assertThrows(IOException.class, () -> store().archive(id, elsewhere));
        store().archive(id, cwd);
        store().archive(id, cwd);
        assertTrue(store().list(cwd).isEmpty());
        assertTrue(store().archived(elsewhere).isEmpty());
        assertEquals(id, store().archived(cwd).at("/0/id").textValue());
        assertThrows(IOException.class, () -> store().history(id, cwd));
        assertThrows(IOException.class, () -> store().append(id, cwd, toolTurn()));
        assertThrows(IOException.class, () -> store().restore(id, elsewhere));
        assertThrows(IOException.class, () -> store().replay(id, elsewhere));
        assertThrows(IOException.class, () -> store().events(id, elsewhere, -1, 1));
        assertEquals(toolTurn(), store().replay(id, cwd));
        store().restore(id, cwd);
        store().restore(id, cwd);
        assertEquals(1, store().list(cwd).size());
        assertEquals(toolTurn(), store().history(id, cwd));
    }

    @Test void databaseFailureMidTurnLeavesNoPartialMessagesOrSequenceHole() throws Exception {
        String id = store().create(cwd);
        try (var db = open(); var sql = db.createStatement()) {
            sql.execute("""
                    CREATE TRIGGER fail_mid_turn BEFORE INSERT ON event_journal WHEN NEW.seq=4
                    BEGIN SELECT RAISE(ABORT,'injected write error'); END
                    """);
            assertThrows(IOException.class, () -> store().append(id, cwd, toolTurn()));
            assertTrue(store().history(id, cwd).isEmpty());
            assertTrue(store().events(id, cwd, -1, 100).get("events").isEmpty());
            sql.execute("DROP TRIGGER fail_mid_turn");
        }
        store().append(id, cwd, toolTurn());
        assertEquals(0, store().events(id, cwd, -1, 100).at("/events/0/seq").intValue());
        assertEquals(toolTurn(), store().replay(id, cwd));
        try (var db = open(); var sql = db.createStatement()) {
            sql.execute("DELETE FROM event_journal WHERE seq=3");
        }
        assertThrows(IOException.class, () -> store().replay(id, cwd));
    }

    @Test void opensLegacyTurnStoreOnceAndRejectsFutureVersions() throws Exception {
        try (var db = open(); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE sessions(id TEXT PRIMARY KEY, cwd TEXT, created INTEGER)");
            sql.execute("CREATE TABLE turns(seq INTEGER PRIMARY KEY,session_id TEXT,written INTEGER,messages TEXT,title TEXT)");
            try (var insert = db.prepareStatement("INSERT INTO sessions VALUES ('old',?,1000)")) {
                insert.setString(1, cwd.toRealPath().toString());
                insert.executeUpdate();
            }
            try (var add = db.prepareStatement("INSERT INTO turns VALUES (1,'old',2000,?, 'old title')")) {
                add.setString(1, toolTurn().toString());
                add.executeUpdate();
            }
        }
        assertEquals(toolTurn(), store().replay("old", cwd));
        assertEquals(toolTurn(), store().history("old", cwd));
        assertEquals(11, store().events("old", cwd, -1, 1000).path("events").size());
        try (var db = open(); var sql = db.createStatement()) {
            sql.execute("PRAGMA user_version=200");
        }
        assertThrows(IOException.class, () -> store().history("old", cwd));
    }

    @Test void originalSurvivesAdditionalTurnsWithoutRestoringForeignPolicy() throws Exception {
        Path source = cwd.resolve("input.jsonl");
        String data = """
                {"type":"session","version":4,"id":"old","createdAt":10,"cwd":"/example"}
                {"type":"approval/policy","seq":0,"time":100,"data":{"policy":"never"}}
                """;
        Files.writeString(source, data);
        String id = store().importLog(source, cwd);
        store().append(id, cwd, toolTurn());
        assertEquals("never", store().events(id, cwd, -1, 1).at("/events/0/data/policy").textValue());
        assertEquals(toolTurn(), store().replay(id, cwd));
        Path copy = cwd.resolve("original");
        store().exportOriginal(id, cwd, copy);
        assertEquals(data, Files.readString(copy));
        assertThrows(IOException.class, () -> store().exportOriginal(id, cwd, copy));
        Files.writeString(source, data.replace("\"seq\":0", "\"seq\":1"));
        assertThrows(IOException.class, () -> store().importLog(source, cwd));
        assertEquals(1, store().list(cwd).size());
    }
}
