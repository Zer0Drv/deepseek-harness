package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Session-local V4 sequence numbers. Mutations run inside the session store's write transaction. */
final class Journal {
    private Journal() {}

    static void install(Connection db) throws SQLException, IOException {
        try (var sql = db.createStatement()) {
            sql.execute("""
                    CREATE TABLE event_journal (
                        session_id TEXT NOT NULL REFERENCES sessions(id),
                        seq INTEGER NOT NULL, turn_number INTEGER NOT NULL,
                        payload TEXT NOT NULL, wire TEXT,
                        PRIMARY KEY(session_id,seq)) WITHOUT ROWID
                    """);
            sql.execute("""
                    CREATE TABLE originals (
                        session_id TEXT PRIMARY KEY REFERENCES sessions(id), bytes BLOB NOT NULL)
                    """);
            sql.execute("""
                    CREATE TABLE archives (
                        session_id TEXT PRIMARY KEY REFERENCES sessions(id), archived_at INTEGER NOT NULL)
                    """);
            // Preserve legacy turn records. A failed upgrade rolls back the whole migration.
            try (var rows = sql.executeQuery("SELECT session_id,written,messages FROM turns ORDER BY session_id,seq")) {
                while (rows.next()) {
                    append(db, rows.getString(1), rows.getLong(2), MAPPER.readValue(rows.getString(3), ArrayNode.class));
                }
            }
        }
    }

    static void saveOriginal(Connection db, String id, Transcript.Imported source) throws SQLException, IOException {
        try (var stmt = db.prepareStatement("INSERT INTO originals VALUES (?,?)")) {
            stmt.setString(1, id);
            stmt.setBytes(2, source.original());
            stmt.executeUpdate();
        }
        if (!source.v4().isEmpty()) write(db, id, 0, source.v4(), null);
    }

    private record Position(int turn, int next) {}

    private static Position position(Connection db, String id) throws SQLException {
        int next = 0;
        int turn = 0;
        try (var stmt = db.prepareStatement("""
                SELECT seq,turn_number FROM event_journal WHERE session_id=? ORDER BY seq DESC LIMIT 1
                """)) {
            stmt.setString(1, id);
            try (var rows = stmt.executeQuery()) {
                if (rows.next()) {
                    next = Math.addExact(rows.getInt(1), 1);
                    turn = rows.getInt(2);
                }
            }
        }
        return new Position(turn, next);
    }

    static void failure(Connection db, String id, boolean cancelled) throws SQLException, IOException {
        var pos = position(db, id);
        long time = System.currentTimeMillis();
        var start = MAPPER.createObjectNode().put("type", "turn/start").put("seq", pos.next()).put("time", time);
        start.putObject("data").put("turn", pos.turn() + 1);
        var end = MAPPER.createObjectNode().put("type", "turn/end").put("seq", pos.next() + 1).put("time", time);
        var reason = end.putObject("data").put("turn", pos.turn() + 1).putObject("reason");
        if (cancelled) reason.put("kind", "aborted").putObject("reason").put("kind", "user");
        else reason.put("kind", "error").putObject("error").put("code", "UNKNOWN").put("message", "Agent execution failed");
        write(db, id, pos.turn(), List.of(start, end), null);
    }

    static void append(Connection db, String id, long written, ArrayNode messages) throws SQLException, IOException {
        var pos = position(db, id);
        var events = new V4Turn(pos.turn() + 1, pos.next(), written).encode(messages);
        // V4 canonicalizes string content to blocks and has no slot for some provider fields.
        // Keep a private wire copy only for turns that would otherwise lose those details.
        var check = new Transcript();
        for (var event : events) check.event(event);
        var decoded = check.finish();
        boolean same = decoded.size() == 1 && decoded.getFirst().equals(messages);
        write(db, id, pos.turn(), events, same ? null : MAPPER.writeValueAsString(messages));
    }

    private static void write(Connection db, String id, int turn, List<ObjectNode> events, String wire)
            throws SQLException, IOException {
        try (var stmt = db.prepareStatement("INSERT INTO event_journal VALUES (?,?,?,?,?)")) {
            for (var event : events) {
                String type = event.get("type").textValue();
                if (type.equals("turn/start")) turn++;
                stmt.setString(1, id);
                stmt.setInt(2, event.get("seq").intValue());
                stmt.setInt(3, turn);
                stmt.setString(4, MAPPER.writeValueAsString(event));
                stmt.setString(5, type.equals("turn/end") ? wire : null);
                stmt.executeUpdate();
            }
        }
        try (var stmt = db.createStatement(); var version = stmt.executeQuery("PRAGMA user_version")) {
            if (version.getInt(1) >= 2) SessionIndex.append(db, id, events);
        }
    }

    static ObjectNode page(Connection db, String id, long after, int limit) throws SQLException, IOException {
        var page = MAPPER.createObjectNode();
        var items = page.putArray("events");
        try (var stmt = db.prepareStatement("""
                SELECT seq,payload FROM event_journal WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?
                """)) {
            stmt.setString(1, id);
            stmt.setLong(2, after);
            stmt.setInt(3, limit + 1);
            try (var rows = stmt.executeQuery()) {
                long cursor = after;
                while (items.size() < limit && rows.next()) {
                    cursor = rows.getLong(1);
                    items.add(MAPPER.readTree(rows.getString(2)));
                }
                return page.put("next", cursor).put("hasMore", items.size() == limit && rows.next());
            }
        }
    }

    static ArrayNode replay(Connection db, String id) throws SQLException, IOException {
        var history = MAPPER.createArrayNode();
        var transcript = new Transcript();
        try (var stmt = db.prepareStatement("""
                SELECT seq,payload,wire FROM event_journal WHERE session_id=? ORDER BY seq
                """)) {
            stmt.setString(1, id);
            try (var rows = stmt.executeQuery()) {
                long expected = 0;
                while (rows.next()) {
                    var event = MAPPER.readTree(rows.getString(2));
                    if (rows.getLong(1) != expected || event.path("seq").asLong(-1) != expected++) {
                        throw new IOException("Session journal has a sequence gap");
                    }
                    transcript.event(event);
                    if ("turn/end".equals(event.path("type").asText())) {
                        var projected = transcript.finish();
                        String wire = rows.getString(3);
                        if (wire != null) history.addAll(MAPPER.readValue(wire, ArrayNode.class));
                        else projected.forEach(history::addAll);
                        transcript = new Transcript();
                    }
                }
            }
        }
        transcript.finish();
        return history;
    }
}
