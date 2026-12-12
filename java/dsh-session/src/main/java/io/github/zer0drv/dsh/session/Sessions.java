package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/**
 * Workspace-bound sessions. The database is private to the Java runtime.
 * Each turn is an immutable record. No connection lives beyond an operation.
 */
public final class Sessions {
    private final Path home;

    public Sessions(Path home) {
        this.home = home.toAbsolutePath().normalize();
    }

    public String create(Path cwd) throws IOException {
        return create("session-" + UUID.randomUUID(), cwd);
    }

    /** Adopt a caller-supplied SDK identity without allowing implicit replacement. */
    public String create(String id, Path cwd) throws IOException {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new IOException("Invalid session id");
        return create(id, cwd, List.of());
    }

    private String create(String id, Path cwd, List<ArrayNode> turns) throws IOException {
        String workspace = workspace(cwd);
        return database(connection -> {
            connection.setAutoCommit(false);
            try (var insert = connection.prepareStatement("INSERT INTO sessions(id, cwd, created) VALUES (?, ?, ?)")) {
                insert.setString(1, id);
                insert.setString(2, workspace);
                insert.setLong(3, System.currentTimeMillis());
                insert.executeUpdate();
                for (var messages : turns) insertTurn(connection, id, workspace, messages);
                connection.commit();
                return id;
            } catch (SQLException | IOException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            }
        });
    }

    public ArrayNode history(String id, Path cwd) throws IOException {
        ArrayNode history = MAPPER.createArrayNode();
        read(id, cwd, (created, written, turn) -> {
            if (turn != null) history.addAll(turn);
        });
        return history;
    }

    /** Atomically append newly committed messages, never the previously loaded history. */
    public void append(String id, Path cwd, ArrayNode messages) throws IOException {
        String workspace = workspace(cwd);
        database(connection -> {
            insertTurn(connection, id, workspace, messages);
            return null;
        });
    }

    public ArrayNode list(Path cwd) throws IOException {
        String workspace = workspace(cwd);
        return database(connection -> {
            var sessions = MAPPER.createArrayNode();
            try (var query = connection.prepareStatement("""
                    SELECT s.id, COALESCE(
                       (SELECT written FROM turns WHERE session_id=s.id ORDER BY seq DESC LIMIT 1),
                       s.created) AS updated,
                       (SELECT title FROM turns WHERE session_id=s.id AND title<>'' ORDER BY seq LIMIT 1) AS title
                    FROM sessions s WHERE s.cwd=? ORDER BY updated DESC, s.rowid DESC
                    """)) {
                query.setString(1, workspace);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        String id = rows.getString("id");
                        String title = rows.getString("title");
                        sessions.addObject().put("id", id).put("cwd", workspace)
                                .put("updatedAt", rows.getLong("updated")).put("title", title == null ? id : title);
                    }
                }
            }
            return sessions;
        });
    }

    /** Import transcript messages only, assigning a fresh identity and ignoring the log's policy. */
    public String importLog(Path file, Path cwd) throws IOException {
        return create("session-" + UUID.randomUUID(), cwd, Transcript.read(file));
    }

    /** Export to a new file. The .zstd and .zst suffixes select checksummed Zstandard frames. */
    public void exportLog(String id, Path cwd, Path file) throws IOException {
        String workspace = workspace(cwd);
        try (var export = new Transcript.Writer(file, id, workspace)) {
            read(id, Path.of(workspace), export::write);
            export.finish();
        }
    }

    @FunctionalInterface
    private interface Visitor {
        void accept(long created, long written, ArrayNode messages) throws IOException;
    }

    private void read(String id, Path cwd, Visitor visitor) throws IOException {
        String workspace = workspace(cwd);
        database(connection -> {
            // LEFT JOIN distinguishes an empty session from an unknown or inaccessible one.
            try (var query = connection.prepareStatement("""
                    SELECT s.created, t.written, t.messages FROM sessions s LEFT JOIN turns t ON s.id=t.session_id
                    WHERE s.id=? AND s.cwd=? ORDER BY t.seq
                    """)) {
                query.setString(1, id);
                query.setString(2, workspace);
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) throw unavailable();
                    do {
                        String json = rows.getString("messages");
                        ArrayNode messages = json == null ? null : MAPPER.readValue(json, ArrayNode.class);
                        visitor.accept(rows.getLong("created"), rows.getLong("written"), messages);
                    } while (rows.next());
                }
            }
            return null;
        });
    }

    private static void insertTurn(Connection connection, String id, String workspace, ArrayNode messages)
            throws SQLException, IOException {
        if (messages == null || messages.isEmpty()) throw new IOException("Cannot append an empty turn");
        for (var message : messages) {
            String role = message.path("role").asText();
            var content = message.path("content");
            if (!(role.equals("user") || role.equals("assistant")) || !(content.isArray() || content.isTextual())) {
                throw new IOException("Expected a user or assistant message with text or block content");
            }
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO turns(session_id, written, messages, title)
                SELECT id, ?, ?, ? FROM sessions WHERE id=? AND cwd=?
                """)) {
            insert.setLong(1, System.currentTimeMillis());
            insert.setString(2, MAPPER.writeValueAsString(messages));
            insert.setString(3, title(messages));
            insert.setString(4, id);
            insert.setString(5, workspace);
            if (insert.executeUpdate() != 1) throw unavailable();
        }
    }

    private static String title(ArrayNode messages) {
        for (var message : messages) {
            if (!"user".equals(message.path("role").asText())) continue;
            JsonNode content = message.path("content");
            String text = content.asText("");
            for (var block : content) {
                if ("text".equals(block.path("type").asText())) {
                    text = block.path("text").asText("");
                    break;
                }
            }
            text = text.strip().replaceAll("\\s+", " ");
            if (!text.isEmpty()) return text.codePointCount(0, text.length()) <= 64
                    ? text : text.substring(0, text.offsetByCodePoints(0, 64)) + "…";
        }
        return "";
    }

    private static String workspace(Path cwd) throws IOException {
        Path path = cwd.toRealPath();
        if (!Files.isDirectory(path)) throw new IOException("Workspace must be a directory");
        return path.toString();
    }

    private static IOException unavailable() {
        return new IOException("Session not found in this workspace");
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run(Connection connection) throws SQLException, IOException;
    }

    private <T> T database(Operation<T> operation) throws IOException {
        Files.createDirectories(home);
        String url = "jdbc:sqlite:" + home.resolve("java-sessions.sqlite").toUri().toASCIIString();
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=10000");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS sessions (
                        id TEXT PRIMARY KEY NOT NULL, cwd TEXT NOT NULL, created INTEGER NOT NULL)
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS turns (
                        seq INTEGER PRIMARY KEY, session_id TEXT NOT NULL REFERENCES sessions(id),
                        written INTEGER NOT NULL, messages TEXT NOT NULL, title TEXT NOT NULL)
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS turns_session_seq ON turns(session_id, seq)");
            statement.execute("CREATE INDEX IF NOT EXISTS sessions_cwd ON sessions(cwd)");
            return operation.run(connection);
        } catch (SQLException ex) {
            throw new IOException("Session database operation failed", ex);
        }
    }
}
