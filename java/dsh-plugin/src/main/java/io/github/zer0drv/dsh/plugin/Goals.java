package io.github.zer0drv.dsh.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** Explicitly enabled goal tracking. No scheduler or implicit continuation. */
public final class Goals {
    private static final List<String> ACTIONS = List.of("edit", "pause", "resume", "complete", "blocked");
    private static final long MAX_SAFE = 9_007_199_254_740_991L;
    private static final int MAX_TEXT = 8_192;
    private static final int MAX_FILE = 128 * 1024;
    private final Path file;

    public Goals(Path home, Path cwd, String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) throw new IllegalArgumentException("Missing session ID");
        String scope = cwd.toRealPath() + "\0" + sessionId;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(scope.getBytes(UTF_8));
            file = home.toAbsolutePath().normalize().resolve("goals").resolve(HexFormat.of().formatHex(digest) + ".json");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public List<Tool> tools() {
        return List.of(new GoalTool("get_goal"), new GoalTool("create_goal"), new GoalTool("update_goal"));
    }

    /** Detached view. Active goals are always disarmed in this local implementation. */
    public ObjectNode get() throws IOException {
        if (Files.notExists(file.getParent(), NOFOLLOW_LINKS)) return none();
        if (!Files.isDirectory(file.getParent(), NOFOLLOW_LINKS)) throw new IOException("Invalid goal directory");
        if (Files.notExists(file, NOFOLLOW_LINKS)) return none();
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Invalid goal file");
        try (var stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(MAX_FILE + 1);
            if (bytes.length > MAX_FILE || !(MAPPER.readTree(bytes) instanceof ObjectNode state)
                    || !state.has("goal")) throw new IOException("Invalid goal state");
            var item = state.get("goal");
            if (item.isNull()) return none();
            if (!item.isObject() || !item.path("id").isTextual() || !positive(item.path("revision"))
                    || !item.path("objective").isTextual() || !positive(item.path("maxGoalRounds"))
                    || !Set.of("active", "paused", "blocked", "complete").contains(item.path("phase").asText())
                    || !"disarmed".equals(state.path("activation").asText())) throw new IOException("Malformed goal");
            return state;
        }
    }

    /** Process a direct human command without sending it to the model. */
    public ObjectNode command(String text) throws IOException {
        String body = text.strip().replaceFirst("^/goal(?:\\s+|$)", "");
        return switch (body) {
            case "" -> get();
            case "pause", "resume", "clear" -> change(body, MAPPER.createObjectNode(), true);
            case "edit" -> throw new IllegalArgumentException("Expected a replacement objective");
            default -> {
                if (body.matches("(?s)^edit\\s+.*")) {
                    yield change("edit", MAPPER.createObjectNode().put("objective", body.substring(4)), true);
                }
                yield create(MAPPER.createObjectNode().put("objective", body));
            }
        };
    }

    private static ObjectNode none() { return MAPPER.createObjectNode().putNull("goal"); }

    private static String text(JsonNode input, String key) {
        String value = input.path(key).textValue();
        if (value == null || value.isBlank() || value.length() > MAX_TEXT) {
            throw new IllegalArgumentException(key + " must be nonempty and at most 8192 characters");
        }
        return value.strip();
    }

    private static boolean positive(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() > 0 && node.longValue() <= MAX_SAFE;
    }

    private static long cap(JsonNode input) {
        if (!input.has("max_goal_rounds")) return 256;
        if (!positive(input.get("max_goal_rounds"))) throw new IllegalArgumentException("Invalid max_goal_rounds");
        return input.get("max_goal_rounds").longValue();
    }

    private ObjectNode create(ObjectNode input) throws IOException {
        String objective = text(input, "objective");
        long max = cap(input);
        return mutate(state -> {
            if (!state.path("goal").isNull() && !"complete".equals(state.at("/goal/phase").asText())) {
                throw new IllegalStateException("An unfinished goal already exists");
            }
            state.putObject("goal").put("id", "goal-" + UUID.randomUUID()).put("revision", 1L)
                    .put("objective", objective).put("phase", "active").put("roundsStarted", 0).put("maxGoalRounds", max);
            return state.put("activation", "disarmed");
        });
    }

    private ObjectNode change(String action, ObjectNode args, boolean human) throws IOException {
        return mutate(state -> {
            if (!(state.get("goal") instanceof ObjectNode goal)) throw new IllegalStateException("No current goal");
            long revision = goal.get("revision").longValue();
            if (!human && (!goal.get("id").equals(args.get("goal_id")) || !positive(args.path("revision"))
                    || revision != args.get("revision").longValue())) {
                throw new IllegalStateException("Stale goal ID or revision. Read the current goal first.");
            }
            String phase = goal.get("phase").textValue();
            if (action.equals("clear") && human) return none();
            if (revision >= MAX_SAFE) throw new IllegalStateException("Goal revision exhausted");
            if (!action.equals("edit") && (args.has("objective") || args.has("max_goal_rounds"))
                    || !action.equals("blocked") && args.has("blocked_reason")) {
                throw new IllegalArgumentException("Unexpected fields for goal action");
            }
            switch (action) {
                case "edit" -> {
                    if (!args.has("objective") && !args.has("max_goal_rounds")) {
                        throw new IllegalArgumentException("Provide a replacement objective or round limit");
                    }
                    if (args.has("objective")) goal.put("objective", text(args, "objective"));
                    if (args.has("max_goal_rounds")) goal.put("maxGoalRounds", cap(args));
                }
                case "pause", "blocked" -> {
                    if (!phase.equals("active")) throw new IllegalStateException("Expected an active goal");
                    if (action.equals("pause")) goal.put("phase", "paused");
                    else {
                        goal.put("phase", "blocked");
                        goal.putObject("blockedReason").put("code", "model-reported")
                                .put("message", text(args, "blocked_reason"));
                    }
                }
                case "resume" -> {
                    if (phase.equals("complete")) throw new IllegalStateException("Completed goal");
                    if (!human && phase.equals("paused")) throw new IllegalStateException("Only the user can resume a paused goal");
                    goal.put("phase", "active").remove("blockedReason");
                }
                case "complete" -> {
                    if (phase.equals("complete")) throw new IllegalStateException("Goal already complete");
                    goal.put("phase", "complete").remove("blockedReason");
                }
                default -> throw new IllegalArgumentException("Unknown goal action");
            }
            goal.put("revision", revision + 1);
            return state;
        });
    }

    private ObjectNode mutate(UnaryOperator<ObjectNode> apply) throws IOException {
        Path folder = file.getParent();
        Files.createDirectories(folder);
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) throw new IOException("Invalid goal directory");
        try (var channel = FileChannel.open(file.resolveSibling(file.getFileName() + ".lock"), CREATE, WRITE, NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("Goal update already in progress");
            ObjectNode next = apply.apply(get());
            byte[] bytes = MAPPER.writeValueAsBytes(next);
            if (bytes.length > MAX_FILE) throw new IOException("Goal state too large");
            Path temp = Files.createTempFile(folder, ".goal-", ".tmp");
            try {
                Files.write(temp, bytes, WRITE, NOFOLLOW_LINKS);
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
            return next;
        } catch (OverlappingFileLockException concurrent) {
            throw new IOException("Goal update already in progress", concurrent);
        }
    }

    private final class GoalTool implements Tool {
        private final String name;

        GoalTool(String name) { this.name = name; }
        public String name() { return name; }
        public String description() {
            return switch (name) {
                case "get_goal" -> "Read this session's current goal, including the ID and revision for update_goal.";
                case "create_goal" -> "Track the user's long-running objective in this session. Never starts automatic work.";
                default -> "Use the exact goal_id and revision. Only mark complete when achieved. Explain blockers in "
                        + "blocked_reason. Edit, pause or resume only on a direct human request.";
            };
        }

        public ObjectNode schema() {
            var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
            var fields = schema.putObject("properties");
            if (name.equals("get_goal")) return schema;
            fields.putObject("objective").put("type", "string").put("maxLength", MAX_TEXT);
            fields.putObject("max_goal_rounds").put("type", "integer").put("minimum", 1).put("maximum", MAX_SAFE);
            var required = schema.putArray("required");
            if (name.equals("create_goal")) required.add("objective");
            else {
                required.add("goal_id").add("revision").add("action");
                fields.putObject("goal_id").put("type", "string");
                fields.putObject("revision").put("type", "integer").put("minimum", 1);
                var choices = fields.putObject("action").put("type", "string").putArray("enum");
                ACTIONS.forEach(choices::add);
                fields.putObject("blocked_reason").put("type", "string").put("maxLength", MAX_TEXT);
            }
            return schema;
        }

        public String execute(ObjectNode input) throws IOException {
            var fields = schema().get("properties");
            for (var field : input.properties()) {
                String key = field.getKey();
                if (!fields.has(key)) throw new IllegalArgumentException("Unknown goal argument");
            }
            ObjectNode value = switch (name) {
                case "get_goal" -> get();
                case "create_goal" -> create(input);
                default -> change(text(input, "action"), input, false);
            };
            return value.toString();
        }
    }
}
