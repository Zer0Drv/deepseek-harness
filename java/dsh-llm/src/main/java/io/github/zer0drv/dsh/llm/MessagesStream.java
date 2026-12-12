package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** One Messages response. Block order is given by start events, not by numeric index. */
final class MessagesStream extends SseStream {
    private final Map<Integer, Block> open = new HashMap<>();
    private final Set<Integer> seen = new HashSet<>();
    private final Set<String> callIds = new HashSet<>();
    private boolean started;
    private String reason;

    MessagesStream(Consumer<String> sink) {
        super(sink);
    }

    @Override
    boolean accept(String event, String data) throws Failure {
        ObjectNode frame = object(data);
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
            if (kind.equals("text")) publish(chunk);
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
