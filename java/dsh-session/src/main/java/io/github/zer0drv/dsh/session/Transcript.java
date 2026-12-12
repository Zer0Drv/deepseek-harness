package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Transcript interchange only. Never execute historical calls or restore operational settings. */
final class Transcript {
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private final List<ArrayNode> turns = new ArrayList<>();
    private final Set<String> pending = new LinkedHashSet<>();
    private ArrayNode current;

    record Imported(byte[] original, List<ObjectNode> v4, List<ArrayNode> turns) {}

    static Imported read(Path file) throws IOException {
        var transcript = new Transcript();
        byte[] original;
        try (var source = Files.newInputStream(file)) {
            original = source.readNBytes(MAX_BYTES + 1);
        }
        if (original.length > MAX_BYTES) throw new IOException("Transcript exceeds 64 MiB");
        List<ObjectNode> events = new ArrayList<>();
        try (var raw = new BufferedInputStream(new ByteArrayInputStream(original));
             var decoded = decode(raw)) {
            byte[] bytes = decoded.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("Transcript exceeds 64 MiB after decoding");
            try (var lines = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes),
                    StandardCharsets.UTF_8.newDecoder()))) {
                JsonNode header = parse(lines.readLine());
                JsonNode version = header.path("version");
                if (!header.path("type").asText().equals("session") || !version.isIntegralNumber()
                        || !version.canConvertToInt() || version.intValue() < 0 || version.intValue() > 4
                        || !header.path("id").isTextual()) throw new IOException("Unsupported session header");
                for (String line; (line = lines.readLine()) != null;) {
                    if (line.isBlank()) continue;
                    var row = (ObjectNode) parse(line);
                    transcript.event(row);
                    if (version.intValue() == 4) {
                        // Sanitized upstream fixtures omit seq and time. Real logs must be contiguous.
                        if (row.has("seq") && (!row.get("seq").isIntegralNumber() ||
                                !row.get("seq").canConvertToInt() || row.get("seq").intValue() != events.size())) {
                            throw new IOException("Unexpected session sequence at event " + events.size());
                        }
                        if (!row.has("seq")) row.put("seq", events.size());
                        if (!row.has("time")) row.put("time", header.path("createdAt").asLong());
                        events.add(row);
                    }
                }
            }
        }
        return new Imported(original, events, transcript.finish());
    }

    List<ArrayNode> finish() throws IOException {
        if (current != null) throw new IOException("Incomplete turn in transcript");
        return turns;
    }

    private static InputStream decode(BufferedInputStream raw) throws IOException {
        raw.mark(4);
        boolean compressed = Arrays.equals(raw.readNBytes(4), new byte[]{0x28, (byte) 0xb5, 0x2f, (byte) 0xfd});
        raw.reset();
        if (!compressed) return raw;
        return new ZstdInputStream(raw).setLongMax(26);
    }

    private static JsonNode parse(String line) throws IOException {
        if (line == null) throw new IOException("Empty transcript");
        JsonNode row = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(line);
        if (row == null || !row.isObject() || !row.path("type").isTextual()) throw new IOException("Invalid session row");
        return row;
    }

    void event(JsonNode row) throws IOException {
        JsonNode data = row.path("data");
        // Import the human transcript independently of compaction and other synthetic injections.
        if ("user/message".equals(row.path("type").asText()) && !"user".equals(data.path("source").path("kind").asText())) return;
        if (row.has("surfaceOp") && !"append".equals(row.path("surfaceOp").asText())
                && Set.of("user/message", "assistant/message", "tool/result").contains(row.path("type").asText())) {
            throw new IOException("Replacing message ranges is unsupported in transcript import");
        }
        switch (row.path("type").asText()) {
            case "session" -> throw new IOException("Duplicate session header");
            case "turn/start" -> {
                if (current != null) throw new IOException("Nested turn");
                current = MAPPER.createArrayNode();
            }
            case "turn/end" -> {
                requireTurn();
                if (!pending.isEmpty()) throw new IOException("Missing tool result");
                if (!current.isEmpty()) turns.add(current);
                current = null;
            }
            case "user/message" -> addMessage("user", data.path("content"));
            case "assistant/message" -> addMessage("assistant", data.path("message").path("content"));
            case "tool/result" -> {
                var message = data.path("message");
                if ("tool".equals(message.path("role").asText())) addResult(message);
                else {
                    var legacy = message.path("content");
                    if (!legacy.isArray() || legacy.isEmpty()) throw new IOException("Invalid legacy tool result");
                    for (var block : legacy) addResult(block);
                }
            }
            default -> { /* Stream fragments, discarded attempts, prompts and policies are not messages. */ }
        }
    }

    private void requireTurn() throws IOException {
        if (current == null) throw new IOException("Expected an open turn");
    }

    private void addMessage(String role, JsonNode content) throws IOException {
        requireTurn();
        if (!pending.isEmpty() || !content.isArray()) throw new IOException("Invalid message order or content");
        var blocks = current.addObject().put("role", role).putArray("content");
        for (var block : content) {
            switch (block.path("type").asText()) {
                case "text" -> blocks.addObject().put("type", "text").put("text", field(block, "text"));
                case "image" -> blocks.add(imageNotice(block));
                case "reasoning" -> blocks.addObject().put("type", "thinking").put("thinking", field(block, "text"));
                case "tool-call" -> {
                    String id = field(block, "id");
                    if (!role.equals("assistant") || !pending.add(id)) throw new IOException("Invalid tool call");
                    String args = field(block, "arguments");
                    JsonNode input = historicalInput(args);
                    blocks.addObject().put("type", "tool_use").put("id", id)
                            .put("name", field(block, "name")).set("input", input);
                }
                default -> throw new IOException("Unsupported transcript block");
            }
        }
    }

    // Mirrors the upstream Messages adapter's fallback for an unrepresentable historical call.
    private static JsonNode historicalInput(String args) {
        try {
            JsonNode parsed = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(args);
            if (parsed != null && parsed.isObject()) return parsed;
        } catch (JsonProcessingException ignored) {
            // A tool that failed argument validation can still have a committed error result.
        }
        return MAPPER.createObjectNode();
    }

    // The header's source path may be stale or untrusted. Never fetch attachments while importing.
    private static ObjectNode imageNotice(JsonNode block) {
        String id = block.at("/attachment/attachmentId").asText("");
        String reference = id.matches("sha256:[a-fA-F0-9]{64}") ? " " + id : "";
        return MAPPER.createObjectNode().put("type", "text").put("text", "[Image unavailable" + reference + "]");
    }

    private void addResult(JsonNode result) throws IOException {
        requireTurn();
        String id = field(result, "toolCallId");
        if (!pending.remove(id)) throw new IOException("Tool result has no matching call");
        var previous = current.get(current.size() - 1);
        var blocks = "user".equals(previous.path("role").asText())
                ? (ArrayNode) previous.path("content") : current.addObject().put("role", "user").putArray("content");
        var content = result.path("content");
        if (!content.isArray()) throw new IOException("Expected tool result blocks");
        var projected = MAPPER.createArrayNode();
        for (var block : content) {
            projected.add("image".equals(block.path("type").asText()) ? imageNotice(block) : block);
        }
        blocks.addObject().put("type", "tool_result").put("tool_use_id", id)
                .put("is_error", result.path("isError").asBoolean()).set("content", textBlocks(projected));
    }

    static ArrayNode textBlocks(JsonNode content) throws IOException {
        var blocks = MAPPER.createArrayNode();
        if (content.isTextual()) blocks.addObject().put("type", "text").put("text", content.textValue());
        else if (content.isArray()) {
            for (var block : content) {
                if (!"text".equals(block.path("type").asText())) throw new IOException("Only text blocks supported here");
                blocks.addObject().put("type", "text").put("text", field(block, "text"));
            }
        } else throw new IOException("Expected text or block list");
        return blocks;
    }

    static String field(JsonNode value, String key) throws IOException {
        if (!value.path(key).isTextual()) throw new IOException("Missing text field " + key);
        return value.get(key).textValue();
    }

    /** Publish only after the full snapshot has been encoded. Never replace an existing file. */
    static final class Writer implements AutoCloseable {
        private final Path target;
        private final Path temp;
        private final String id;
        private final String workspace;
        private final boolean compressed;
        private int turn;
        private int sequence;

        Writer(Path file, String id, String workspace) throws IOException {
            this.target = file.toAbsolutePath();
            this.id = id;
            this.workspace = workspace;
            compressed = file.toString().endsWith(".zstd") || file.toString().endsWith(".zst");
            temp = Files.createTempFile(target.getParent(), ".dsh-", ".part");
        }

        void write(long created, long written, ArrayNode messages) throws IOException {
            if (turn == 0) {
                var header = MAPPER.createObjectNode().put("type", "session").put("version", 4).put("id", id)
                        .put("createdAt", created).put("cwd", workspace).put("isSeeded", false).put("delegationDepth", 0);
                frame(List.of(header));
            }
            if (messages != null) {
                var events = new V4Turn(++turn, sequence, written).encode(messages);
                frame(events);
                sequence += events.size();
            }
        }

        private void frame(List<ObjectNode> events) throws IOException {
            try (var raw = Files.newOutputStream(temp, java.nio.file.StandardOpenOption.APPEND);
                 var out = compressed ? new ZstdOutputStream(raw).setChecksum(true) : raw) {
                for (var event : events) {
                    out.write(MAPPER.writeValueAsBytes(event));
                    out.write('\n');
                }
            }
        }

        void finish() throws IOException {
            Files.move(temp, target);
        }

        public void close() throws IOException {
            Files.deleteIfExists(temp);
        }
    }
}
