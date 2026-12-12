package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.llm.DeepSeek.Failure;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** One Messages response. Block order is given by start events, not by numeric index. */
final class MessagesStream {
    private static final ObjectReader JSON = MAPPER.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final int MAX_FRAME = 8 * 1024 * 1024;
    private final Consumer<String> sink;
    private final ArrayNode content = MAPPER.createArrayNode();
    private final Map<Integer, Block> open = new HashMap<>();
    private final Set<Integer> seen = new HashSet<>();
    private final Set<String> callIds = new HashSet<>();
    private boolean published;
    private boolean started;
    private String reason;

    MessagesStream(Consumer<String> sink) {
        this.sink = sink;
    }

    boolean published() {
        return published;
    }

    private record Line(String value, IOException failure) {}

    // Blocking HTTP streams do not honor HttpRequest.timeout after headers. Isolate the read so
    // the caller can time out a stalled body or interrupt the turn, then close the body promptly.
    ArrayNode read(InputStream body, Duration idle) throws IOException, InterruptedException {
        var lines = new ArrayBlockingQueue<Line>(32);
        Thread reader = Thread.startVirtualThread(() -> {
            var input = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
            try {
                try {
                    String line;
                    do {
                        line = input.readLine();
                        lines.put(new Line(line, null));
                    } while (line != null);
                } catch (IOException e) {
                    lines.put(new Line(null, e));
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            String event = null;
            var data = new StringBuilder();
            while (true) {
                Line next = lines.poll(idle.toMillis(), TimeUnit.MILLISECONDS);
                if (next == null) throw new Failure("TIMEOUT", true);
                if (next.failure() != null) throw next.failure();
                String line = next.value();
                if (line == null) throw new Failure("STREAM_CLOSED", true);
                if (line.isEmpty()) {
                    if (!data.isEmpty() && accept(event, object(data.toString()))) return content;
                    data.setLength(0);
                    event = null;
                } else if (line.startsWith("data:")) {
                    if (data.length() + line.length() > MAX_FRAME) throw malformed();
                    if (!data.isEmpty()) data.append('\n');
                    data.append(line, line.startsWith("data: ") ? 6 : 5, line.length());
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).strip();
                }
                // SSE comments and unrecognized fields still count as activity.
            }
        } finally {
            reader.interrupt();
        }
    }

    private boolean accept(String event, ObjectNode frame) throws Failure {
        String type = string(frame, "type");
        if (event != null && !event.equals(type)) throw malformed();
        switch (type) {
            case "error" -> throw switch (frame.path("error").path("type").asText()) {
                case "authentication_error", "permission_error" -> new Failure("AUTH", false);
                case "invalid_request_error" -> new Failure("INVALID_REQUEST", false);
                case "rate_limit_error" -> new Failure("RATE_LIMIT", true);
                default -> new Failure("SERVER", true);
            };
            case "message_start" -> {
                if (started) throw malformed();
                started = true;
            }
            case "content_block_start" -> {
                int index = index(frame);
                if (!started || reason != null || !seen.add(index)) throw malformed();
                if (!(frame.get("content_block") instanceof ObjectNode block)) throw malformed();
                open.put(index, new Block(block));
                content.add(block);
            }
            case "content_block_delta" -> {
                Block block = open.get(index(frame));
                if (block == null) throw malformed();
                block.delta(frame.path("delta"));
            }
            case "content_block_stop" -> {
                Block block = open.remove(index(frame));
                if (block == null) throw malformed();
                block.finish();
            }
            case "message_delta" -> {
                if (!started) throw malformed();
                var delta = frame.path("delta");
                if (delta.hasNonNull("stop_reason")) {
                    if (reason != null) throw malformed();
                    reason = string(delta, "stop_reason");
                }
            }
            case "message_stop" -> {
                if (reason == null || !open.isEmpty()) throw malformed();
                if ("max_tokens".equals(reason)) throw new Failure("MAX_TOKENS", false);
                if (!Set.of("end_turn", "stop_sequence", "tool_use").contains(reason)) throw malformed();
                if (content.isEmpty()) throw new Failure("EMPTY_RESPONSE", true);
                if ("tool_use".equals(reason) && callIds.isEmpty()) throw malformed();
                return true;
            }
            default -> { /* Ping or future metadata event. */ }
        }
        return false;
    }

    private static int index(JsonNode node) throws Failure {
        var value = node.path("index");
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) throw malformed();
        return value.intValue();
    }

    private static ObjectNode object(String json) throws Failure {
        try {
            if (JSON.readTree(json) instanceof ObjectNode value) return value;
        } catch (JsonProcessingException ignored) {
            // JSON parser messages can include provider output or tool inputs.
        }
        throw malformed();
    }

    private static String string(JsonNode node, String key) throws Failure {
        String value = node.path(key).textValue();
        if (value == null) throw malformed();
        return value;
    }

    private static Failure malformed() {
        return new Failure("MALFORMED_RESPONSE", false);
    }

    private final class Block {
        final ObjectNode block;
        final String kind;
        final StringBuilder value = new StringBuilder();
        final StringBuilder signature = new StringBuilder();

        Block(ObjectNode block) throws Failure {
            this.block = block;
            kind = string(block, "type");
            switch (kind) {
                case "text", "thinking" -> {
                    append(string(block, kind));
                    if (block.has("signature")) signature.append(string(block, "signature"));
                }
                case "tool_use" -> {
                    String id = string(block, "id");
                    if (id.isBlank() || !callIds.add(id) || string(block, "name").isBlank()
                            || !block.path("input").isObject()) throw malformed();
                }
                default -> throw new Failure("UNSUPPORTED_CONTENT", false);
            }
        }

        void delta(JsonNode delta) throws Failure {
            String type = string(delta, "type");
            if ("thinking".equals(kind) && "signature_delta".equals(type)) {
                signature.append(string(delta, "signature"));
            } else if ("tool_use".equals(kind) && "input_json_delta".equals(type)) {
                append(string(delta, "partial_json"));
            } else if ((kind.equals("text") || kind.equals("thinking")) && type.equals(kind + "_delta")) {
                append(string(delta, kind));
            } else throw malformed();
        }

        void append(String chunk) {
            value.append(chunk);
            if (kind.equals("text") && !chunk.isEmpty()) {
                published = true;
                sink.accept(chunk);
            }
        }

        void finish() throws Failure {
            if (kind.equals("tool_use")) {
                if (!value.isEmpty()) block.set("input", object(value.toString()));
            } else {
                block.put(kind, value.toString());
                if (!signature.isEmpty()) block.put("signature", signature.toString());
            }
        }
    }
}
