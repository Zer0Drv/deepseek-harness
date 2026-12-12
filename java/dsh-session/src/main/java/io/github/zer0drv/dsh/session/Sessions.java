package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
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
        return create(id, cwd, null);
    }

    private String create(String id, Path cwd, Transcript.Imported source) throws IOException {
        String workspace = workspace(cwd);
        return write(connection -> {
            try (var insert = connection.prepareStatement("INSERT INTO sessions(id, cwd, created) VALUES (?, ?, ?)")) {
                insert.setString(1, id);
                insert.setString(2, workspace);
                insert.setLong(3, System.currentTimeMillis());
                insert.executeUpdate();
            }
            if (source != null) {
                Journal.saveOriginal(connection, id, source);
                for (var messages : source.turns()) {
                    insertTurn(connection, id, workspace, messages, source.v4().isEmpty());
                }
            }
            return id;
        });
    }

    public ArrayNode history(String id, Path cwd) throws IOException {
        ArrayNode history = MAPPER.createArrayNode();
        read(id, cwd, false, (created, written, turn) -> {
            if (turn != null) history.addAll(turn);
        });
        return history;
    }

    /** Atomically append newly committed messages, never the previously loaded history. */
    public void append(String id, Path cwd, ArrayNode messages) throws IOException {
        String workspace = workspace(cwd);
        write(connection -> {
            insertTurn(connection, id, workspace, messages, true);
            return null;
        });
    }

    /** Record a failed run without retaining an uncommitted prompt or provider diagnostics. */
    public void recordFailure(String id, Path cwd, boolean cancelled) throws IOException {
        String workspace = workspace(cwd);
        write(db -> {
            requireSession(db, id, workspace);
            try (var query = db.prepareStatement("SELECT 1 FROM archives WHERE session_id=?")) {
                query.setString(1, id);
                try (var rows = query.executeQuery()) {
                    if (rows.next()) throw unavailable();
                }
            }
            Journal.failure(db, id, cancelled);
            return null;
        });
    }

    /** The cursor is exclusive. Pass -1 to request the first page of a session. */
    public ObjectNode events(String id, Path cwd, long after, int limit) throws IOException {
        if (after < -1 || limit < 1 || limit > 1000) throw new IOException("Expected after >= -1 and limit 1..1000");
        return inWorkspace(id, cwd, db -> Journal.page(db, id, after, limit));
    }

    /** Rebuild messages from one consistent journal snapshot without calling tools or a model. */
    public ArrayNode replay(String id, Path cwd) throws IOException {
        return inWorkspace(id, cwd, db -> Journal.replay(db, id));
    }

    public ArrayNode search(Path cwd, String query, int limit) throws IOException {
        if (query == null || query.isBlank() || query.length() > 160 || query.indexOf(0) >= 0
                || limit < 1 || limit > 1000) throw new IOException("Expected 1..160 query characters and a limit of 1..1000");
        String workspace = workspace(cwd);
        return database(db -> SessionIndex.search(db, workspace, query, limit));
    }

    public ObjectNode stats(String id, Path cwd) throws IOException {
        return inWorkspace(id, cwd, db -> SessionIndex.stats(db, id));
    }

    /** Acquire before loading history, and hold through execution and the final commit. */
    public SessionLease claim(String id, Path cwd) throws IOException {
        return inWorkspace(id, cwd, db -> SessionLease.acquire(home, id));
    }

    /** Count durable turns, including failed turns with no committed model-visible messages. */
    public int turnCount(String id, Path cwd) throws IOException {
        String workspace = workspace(cwd);
        return database(db -> {
            try (var stmt = db.prepareStatement("""
                    SELECT coalesce(c.turns,0) FROM sessions s LEFT JOIN counters c ON c.session_id=s.id
                    WHERE s.id=? AND s.cwd=? AND NOT EXISTS (SELECT 1 FROM archives WHERE session_id=s.id)
                    """)) {
                stmt.setString(1, id);
                stmt.setString(2, workspace);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next()) throw unavailable();
                    return Math.toIntExact(rows.getLong(1));
                }
            }
        });
    }

    public void archive(String id, Path cwd) throws IOException {
        try (var lease = claim(id, cwd)) {
            setArchived(id, cwd, true);
        }
    }

    public void restore(String id, Path cwd) throws IOException {
        try (var lease = claim(id, cwd)) {
            setArchived(id, cwd, false);
        }
    }

    private void setArchived(String id, Path cwd, boolean archived) throws IOException {
        String workspace = workspace(cwd);
        write(db -> {
            requireSession(db, id, workspace);
            String sql = archived
                    ? "INSERT OR IGNORE INTO archives(session_id, archived_at) VALUES (?,?)"
                    : "DELETE FROM archives WHERE session_id=?";
            try (var stmt = db.prepareStatement(sql)) {
                stmt.setString(1, id);
                if (archived) stmt.setLong(2, System.currentTimeMillis());
                stmt.executeUpdate();
            }
            return null;
        });
    }

    public ArrayNode list(Path cwd) throws IOException {
        return list(cwd, false);
    }

    public ArrayNode archived(Path cwd) throws IOException {
        return list(cwd, true);
    }

    private ArrayNode list(Path cwd, boolean archived) throws IOException {
        String workspace = workspace(cwd);
        return database(connection -> {
            var sessions = MAPPER.createArrayNode();
            try (var query = connection.prepareStatement("""
                    SELECT s.id, COALESCE(
                       (SELECT written FROM turns WHERE session_id=s.id ORDER BY seq DESC LIMIT 1),
                       s.created) AS updated,
                       (SELECT title FROM turns WHERE session_id=s.id AND title<>'' ORDER BY seq LIMIT 1) AS title
                    FROM sessions s LEFT JOIN archives a ON a.session_id=s.id
                    WHERE s.cwd=? AND (a.session_id IS NOT NULL)=? ORDER BY updated DESC, s.rowid DESC
                    """)) {
                query.setString(1, workspace);
                query.setBoolean(2, archived);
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

    /** Import under a fresh ID. The source policy never grants capabilities to this workspace. */
    public String importLog(Path file, Path cwd) throws IOException {
        return create("session-" + UUID.randomUUID(), cwd, Transcript.read(file));
    }

    /** Preserve the exact bytes of the imported artifact independently of later turns. */
    public void exportOriginal(String id, Path cwd, Path file) throws IOException {
        byte[] bytes = inWorkspace(id, cwd, db -> {
            try (var query = db.prepareStatement("SELECT bytes FROM originals WHERE session_id=?")) {
                query.setString(1, id);
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) throw new IOException("This session has no original import");
                    return rows.getBytes(1);
                }
            }
        });
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), ".dsh-original-", ".part");
        try {
            Files.write(temp, bytes);
            Files.move(temp, file);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Export to a new file. The .zstd and .zst suffixes select checksummed Zstandard frames. */
    public void exportLog(String id, Path cwd, Path file) throws IOException {
        String workspace = workspace(cwd);
        try (var export = new Transcript.Writer(file, id, workspace)) {
            read(id, Path.of(workspace), true, export::write);
            export.finish();
        }
    }

    @FunctionalInterface
    private interface Visitor {
        void accept(long created, long written, ArrayNode messages) throws IOException;
    }

    private void read(String id, Path cwd, boolean includeArchived, Visitor visitor) throws IOException {
        String workspace = workspace(cwd);
        database(connection -> {
            // LEFT JOIN distinguishes an empty session from an unknown or inaccessible one.
            try (var query = connection.prepareStatement("""
                    SELECT s.created, t.written, t.messages FROM sessions s LEFT JOIN turns t ON s.id=t.session_id
                    WHERE s.id=? AND s.cwd=?
                      AND (? OR NOT EXISTS (SELECT 1 FROM archives a WHERE a.session_id=s.id))
                    ORDER BY t.seq
                    """)) {
                query.setString(1, id);
                query.setString(2, workspace);
                query.setBoolean(3, includeArchived);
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

    private static void insertTurn(Connection connection, String id, String workspace, ArrayNode messages, boolean journal)
            throws SQLException, IOException {
        if (messages == null || messages.isEmpty()) throw new IOException("Cannot append an empty turn");
        for (var message : messages) {
            String role = message.path("role").asText();
            var content = message.path("content");
            if (!(role.equals("user") || role.equals("assistant")) || !(content.isArray() || content.isTextual())) {
                throw new IOException("Expected a user or assistant message with text or block content");
            }
        }
        long written = System.currentTimeMillis();
        try (var insert = connection.prepareStatement("""
                INSERT INTO turns(session_id, written, messages, title)
                SELECT id, ?, ?, ? FROM sessions WHERE id=? AND cwd=?
                  AND NOT EXISTS (SELECT 1 FROM archives WHERE session_id=sessions.id)
                """)) {
            insert.setLong(1, written);
            insert.setString(2, MAPPER.writeValueAsString(messages));
            insert.setString(3, title(messages));
            insert.setString(4, id);
            insert.setString(5, workspace);
            if (insert.executeUpdate() != 1) throw unavailable();
        }
        if (journal) Journal.append(connection, id, written, messages);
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

    private <T> T inWorkspace(String id, Path cwd, Operation<T> operation) throws IOException {
        String workspace = workspace(cwd);
        return database(db -> {
            requireSession(db, id, workspace);
            return operation.run(db);
        });
    }

    private static void requireSession(Connection db, String id, String workspace) throws SQLException, IOException {
        try (var query = db.prepareStatement("SELECT 1 FROM sessions WHERE id=? AND cwd=?")) {
            query.setString(1, id);
            query.setString(2, workspace);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw unavailable();
            }
        }
    }

    private <T> T write(Operation<T> operation) throws IOException {
        return database(db -> transaction(db, operation));
    }

    private static <T> T transaction(Connection db, Operation<T> operation) throws SQLException, IOException {
        try (var stmt = db.createStatement()) {
            // Acquire the write lock before reading the next sequence, including across processes.
            stmt.execute("BEGIN IMMEDIATE");
            try {
                T result = operation.run(db);
                stmt.execute("COMMIT");
                return result;
            } catch (IOException | SQLException | RuntimeException failure) {
                try {
                    stmt.execute("ROLLBACK");
                } catch (SQLException suppressed) {
                    failure.addSuppressed(suppressed);
                }
                throw failure;
            }
        }
    }

    private <T> T database(Operation<T> operation) throws IOException {
        Files.createDirectories(home);
        String url = "jdbc:sqlite:" + home.resolve("java-sessions.sqlite").toUri().toASCIIString();
        try (var connection = DriverManager.getConnection(url); var statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=10000");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA synchronous=FULL");
            if (version(connection) != 2) transaction(connection, Sessions::upgrade);
            return operation.run(connection);
        } catch (SQLException ex) {
            throw new IOException("Session database operation failed", ex);
        }
    }

    private static int version(Connection db) throws SQLException {
        try (var stmt = db.createStatement(); var rows = stmt.executeQuery("PRAGMA user_version")) {
            return rows.getInt(1);
        }
    }

    private static Void upgrade(Connection db) throws SQLException, IOException {
        // Another process may have completed migration while we waited for the lock.
        int schema = version(db);
        if (schema == 2) return null;
        if (schema == 1) {
            SessionIndex.install(db);
            try (var statement = db.createStatement()) {
                statement.execute("PRAGMA user_version=2");
            }
            return null;
        }
        if (schema != 0) throw new IOException("Unsupported session database version " + schema);
        try (var statement = db.createStatement()) {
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
            Journal.install(db);
            SessionIndex.install(db);
            statement.execute("PRAGMA user_version=2");
        }
        return null;
    }
}
