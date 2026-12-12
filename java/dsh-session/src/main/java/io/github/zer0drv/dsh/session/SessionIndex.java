package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** A text-only search index and incremental counters, updated in the journal transaction. */
final class SessionIndex {
    private SessionIndex() {}

    static void install(Connection db) throws SQLException, IOException {
        try (var sql = db.createStatement()) {
            sql.execute("CREATE VIRTUAL TABLE session_text USING fts5(session_id UNINDEXED,body,tokenize='trigram')");
            sql.execute("""
                    CREATE TABLE counters (
                        session_id TEXT PRIMARY KEY REFERENCES sessions(id), updated INTEGER NOT NULL,
                        turns INTEGER, events INTEGER, calls INTEGER, errors INTEGER, failures INTEGER, aborted INTEGER)
                    """);
            try (var rows = sql.executeQuery("SELECT session_id,payload FROM event_journal ORDER BY session_id,seq")) {
                String id = null;
                List<ObjectNode> batch = new ArrayList<>();
                while (rows.next()) {
                    String current = rows.getString(1);
                    if (!batch.isEmpty() && (!current.equals(id) || batch.size() == 100)) {
                        append(db, id, batch);
                        batch.clear();
                    }
                    id = current;
                    batch.add(MAPPER.readValue(rows.getString(2), ObjectNode.class));
                }
                if (!batch.isEmpty()) append(db, id, batch);
            }
        }
    }

    static void append(Connection db, String id, List<ObjectNode> rows) throws SQLException {
        int turns = 0, calls = 0, errors = 0, failures = 0, aborted = 0;
        long updated = 0;
        try (var insert = db.prepareStatement("INSERT INTO session_text(session_id,body) VALUES (?,?)")) {
            for (var event : rows) {
                updated = Math.max(updated, event.path("time").asLong());
                String type = event.path("type").asText();
                var data = event.path("data");
                switch (type) {
                    case "turn/end" -> {
                        turns++;
                        String reason = data.at("/reason/kind").asText();
                        if ("error".equals(reason)) failures++;
                        if ("aborted".equals(reason)) aborted++;
                    }
                    case "tool/call" -> calls++;
                    case "tool/result" -> {
                        if (data.at("/message/isError").asBoolean()) errors++;
                    }
                    case "assistant/message", "user/message" -> {
                        if (type.equals("user/message") && !"user".equals(data.at("/source/kind").asText())) continue;
                        var content = type.equals("user/message") ? data.path("content") : data.at("/message/content");
                        for (var block : content) {
                            if (!"text".equals(block.path("type").asText())) continue;
                            insert.setString(1, id);
                            insert.setString(2, block.path("text").asText());
                            insert.executeUpdate();
                        }
                    }
                }
            }
        }
        try (var update = db.prepareStatement("""
                INSERT INTO counters VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(session_id) DO UPDATE SET
                   updated=max(updated,excluded.updated), turns=turns+excluded.turns,
                   events=events+excluded.events, calls=calls+excluded.calls, errors=errors+excluded.errors,
                   failures=failures+excluded.failures, aborted=aborted+excluded.aborted
                """)) {
            update.setString(1, id);
            update.setLong(2, updated);
            update.setInt(3, turns);
            update.setInt(4, rows.size());
            update.setInt(5, calls);
            update.setInt(6, errors);
            update.setInt(7, failures);
            update.setInt(8, aborted);
            update.executeUpdate();
        }
    }

    static ObjectNode stats(Connection db, String id) throws SQLException {
        try (var stmt = db.prepareStatement("""
                SELECT max(s.created,coalesce(c.updated,0)), c.turns,c.events,c.calls,c.errors,c.failures,c.aborted,
                    a.session_id IS NOT NULL FROM sessions s LEFT JOIN counters c ON c.session_id=s.id
                    LEFT JOIN archives a ON a.session_id=s.id WHERE s.id=?
                """)) {
            stmt.setString(1, id);
            try (var row = stmt.executeQuery()) {
                row.next();
                return MAPPER.createObjectNode().put("id", id).put("updatedAt", row.getLong(1))
                        .put("turns", row.getLong(2)).put("events", row.getLong(3)).put("toolCalls", row.getLong(4))
                        .put("toolErrors", row.getLong(5)).put("failures", row.getLong(6))
                        .put("aborted", row.getLong(7)).put("archived", row.getBoolean(8));
            }
        }
    }

    static ArrayNode search(Connection db, String workspace, String query, int limit) throws SQLException {
        // The trigram tokenizer needs at least three Unicode code points. Short searches scan only indexed text.
        boolean trigram = query.codePointCount(0, query.length()) >= 3;
        String predicate = trigram ? "body MATCH ?" : "instr(lower(body),lower(?)) > 0";
        String sql = """
                WITH matches AS (
                    SELECT s.id, max(s.created,c.updated) AS updated, body,
                        row_number() OVER (PARTITION BY s.id ORDER BY f.rowid DESC) AS rn
                    FROM session_text f JOIN sessions s ON s.id=f.session_id
                    JOIN counters c ON c.session_id=s.id LEFT JOIN archives a ON a.session_id=s.id
                    WHERE s.cwd=? AND a.session_id IS NULL AND %s
                )
                SELECT id, updated, substr(body,max(1,instr(lower(body),lower(?))-40),200),
                    (SELECT title FROM turns WHERE session_id=matches.id AND title<>'' ORDER BY seq LIMIT 1)
                FROM matches WHERE rn=1 ORDER BY updated DESC,id LIMIT ?
                """.formatted(predicate);
        try (var stmt = db.prepareStatement(sql)) {
            stmt.setString(1, workspace);
            stmt.setString(2, trigram ? "\"" + query.replace("\"", "\"\"") + "\"" : query);
            stmt.setString(3, query);
            stmt.setInt(4, limit);
            ArrayNode result = MAPPER.createArrayNode();
            try (var row = stmt.executeQuery()) {
                while (row.next()) {
                    String id = row.getString(1);
                    String title = row.getString(4);
                    result.addObject().put("id", id).put("cwd", workspace).put("updatedAt", row.getLong(2))
                            .put("snippet", row.getString(3)).put("title", title == null ? id : title);
                }
            }
            return result;
        }
    }
}
