package io.github.zer0drv.dsh.plugin;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** User-controlled planning mode and a whole-list todo snapshot per workspace and session. */
public final class Planning {
    private static final List<String> STATUSES = List.of("pending", "in_progress", "completed");
    private static final int MAX_STATE_BYTES = 512 * 1024;
    private final Path state;
    private final Predicate<String> reviewer;

    public Planning(Path home, Path cwd, String sessionId, Predicate<String> reviewer) throws IOException {
        if (sessionId == null || sessionId.isBlank()) throw new IllegalArgumentException("Missing session ID");
        this.reviewer = reviewer;
        Path directory = home.toAbsolutePath().normalize().resolve("planning");
        try {
            String key = cwd.toRealPath() + "\0" + sessionId;
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(UTF_8));
            state = directory.resolve(HexFormat.of().formatHex(hash) + ".json");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public boolean active() throws IOException {
        return load().get("active").booleanValue();
    }

    public void setActive(boolean active) throws IOException {
        update(value -> value.put("active", active).remove("submittedPlan"));
    }

    public List<Tool> tools() throws IOException {
        return active() ? List.of(new Write(), new Read(), new Exit()) : List.of(new Write(), new Read());
    }

    private void checkDirectory() throws IOException {
        Path parent = state.getParent();
        if (!Files.notExists(parent, NOFOLLOW_LINKS) && !Files.isDirectory(parent, NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular planning directory");
        }
    }

    private ObjectNode load() throws IOException {
        checkDirectory();
        if (Files.notExists(state, NOFOLLOW_LINKS)) {
            var value = MAPPER.createObjectNode().put("active", false);
            value.putArray("todos");
            return value;
        }
        if (!Files.isRegularFile(state, NOFOLLOW_LINKS)) throw new IOException("Expected a regular planning file");
        try (var in = Files.newInputStream(state, NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_STATE_BYTES + 1);
            if (bytes.length > MAX_STATE_BYTES || !(MAPPER.readTree(bytes) instanceof ObjectNode value)
                    || !value.path("active").isBoolean() || !value.path("revision").isTextual()
                    || !value.path("todos").isArray()) throw new IOException("Invalid planning state");
            return value;
        }
    }

    /** Hold an interprocess lock only for read-modify-write, never while waiting for a person. */
    private ObjectNode update(java.util.function.Consumer<ObjectNode> change) throws IOException {
        Files.createDirectories(state.getParent());
        checkDirectory();
        Path lockPath = state.resolveSibling(state.getFileName() + ".lock");
        try (var channel = FileChannel.open(lockPath, CREATE, WRITE, NOFOLLOW_LINKS);
             var guard = channel.tryLock()) {
            if (guard == null) throw new IOException("Planning state is busy");
            var value = load();
            change.accept(value);
            value.put("revision", UUID.randomUUID().toString());
            byte[] bytes = MAPPER.writeValueAsBytes(value);
            if (bytes.length > MAX_STATE_BYTES) throw new IOException("Planning state too large");
            Path temp = Files.createTempFile(state.getParent(), ".plan-", ".tmp");
            try {
                Files.write(temp, bytes, WRITE, NOFOLLOW_LINKS);
                Files.move(temp, state, ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            return value;
        } catch (OverlappingFileLockException busy) {
            throw new IOException("Planning state is busy", busy);
        }
    }

    private static ObjectNode object() {
        return MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
    }

    private static String render(ObjectNode state) {
        var result = MAPPER.createObjectNode().put("planMode", state.get("active").booleanValue());
        result.set("todos", state.get("todos"));
        var counts = result.putObject("counts").put("pending", 0).put("inProgress", 0).put("completed", 0);
        for (var item : state.get("todos")) {
            String status = item.path("status").asText();
            String field = status.equals("in_progress") ? "inProgress" : status;
            counts.put(field, counts.path(field).asInt() + 1);
        }
        if (state.has("submittedPlan")) result.set("submittedPlan", state.get("submittedPlan"));
        return result.toString();
    }

    private final class Read implements Tool {
        public String name() { return "todo_read"; }
        public String description() { return "Read this session's todo list, plan mode and last submitted plan."; }
        public ObjectNode schema() { return object().set("properties", MAPPER.createObjectNode()); }
        public String execute(ObjectNode input) throws IOException {
            if (!input.isEmpty()) throw new IllegalArgumentException("todo_read takes no parameters");
            return render(load());
        }
    }

    private final class Write implements Tool {
        public String name() { return "todo_write"; }
        public String description() {
            return "Replace the entire todo list for this session. Use one in_progress task at a time.";
        }
        public ObjectNode schema() {
            var schema = object();
            schema.putArray("required").add("todos");
            var list = schema.putObject("properties").putObject("todos").put("type", "array").put("maxItems", 100);
            var item = object();
            item.putArray("required").add("content").add("status");
            var fields = item.putObject("properties");
            fields.putObject("content").put("type", "string").put("maxLength", 1024);
            var options = fields.putObject("status").put("type", "string").putArray("enum");
            STATUSES.forEach(options::add);
            list.set("items", item);
            return schema;
        }

        public String execute(ObjectNode input) throws IOException {
            if (input.size() != 1 || !(input.get("todos") instanceof ArrayNode list) || list.size() > 100) {
                throw new IllegalArgumentException("Expected a complete list of at most 100 todos");
            }
            var todos = MAPPER.createArrayNode();
            var seen = new HashSet<String>();
            int active = 0;
            for (var item : list) {
                String content = item.path("content").textValue();
                String status = item.path("status").textValue();
                if (item.size() != 2 || content == null || content.isBlank() || content.length() > 1024
                        || !seen.add(content.strip()) || status == null || !STATUSES.contains(status)) {
                    throw new IllegalArgumentException("Each todo needs unique nonempty content and a valid status");
                }
                if ("in_progress".equals(status) && ++active > 1) {
                    throw new IllegalArgumentException("Only one task may be in_progress");
                }
                todos.addObject().put("content", content.strip()).put("status", status);
            }
            return render(update(value -> value.set("todos", todos)));
        }
    }

    private final class Exit implements Tool {
        public String name() { return "exit_plan_mode"; }
        public String description() {
            return "Plan mode is active until approved. Explore and design before acting. Submit the complete "
                    + "Markdown plan for user review before implementation. A rejected plan must be revised.";
        }
        public ObjectNode schema() {
            var schema = object();
            schema.putArray("required").add("plan");
            schema.putObject("properties").putObject("plan").put("type", "string").put("maxLength", 32_768);
            return schema;
        }
        public String execute(ObjectNode input) throws IOException {
            String plan = input.path("plan").textValue();
            if (input.size() != 1 || plan == null || plan.length() > 32_768 || !plan.startsWith("# ")
                    || plan.lines().findFirst().orElse("").substring(2).isBlank()
                    || plan.codePoints().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\t'
                            || Character.getType(ch) == Character.FORMAT)) {
                throw new IllegalArgumentException("Expected a Markdown plan beginning with # and a title");
            }
            var submission = update(value -> {
                if (!value.path("active").asBoolean()) throw new IllegalStateException("Plan mode is inactive");
                value.put("submittedPlan", plan);
            });
            if (reviewer == null) throw new IllegalStateException("No interactive plan review available. Plan mode remains active.");
            boolean approved = reviewer.test(plan);
            if (approved) {
                update(value -> {
                    if (!submission.get("revision").equals(value.get("revision"))) {
                        throw new IllegalStateException("Planning state changed during review. Submit the plan again.");
                    }
                    value.put("active", false);
                });
            }
            return approved ? "Plan approved. Plan mode ended." : "Plan rejected. Stay in plan mode.";
        }
    }
}
