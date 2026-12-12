package io.github.zer0drv.dsh.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static io.github.zer0drv.dsh.session.Transcript.field;
import static io.github.zer0drv.dsh.session.Transcript.textBlocks;

/** Convert committed Messages content into the upstream V4 event vocabulary. */
final class V4Turn {
    private final int turn;
    private final int offset;
    private final long written;
    private final List<ObjectNode> events = new ArrayList<>();
    private final Map<String, Integer> calls = new HashMap<>();
    private int step = 1;
    private boolean answered;

    V4Turn(int turn, int offset, long written) {
        this.turn = turn;
        this.offset = offset;
        this.written = written;
    }

    List<ObjectNode> encode(ArrayNode messages) throws IOException {
        event("turn/start", object().put("turn", turn));
        event("step/start", position());
        for (var message : messages) {
            var content = message.path("content");
            if (content.isTextual()) content = textBlocks(content);
            if ("assistant".equals(message.path("role").asText())) {
                nextStep();
                assistant(content);
                answered = true;
            } else {
                var text = MAPPER.createArrayNode();
                for (var block : content) {
                    if ("tool_result".equals(block.path("type").asText())) result(block);
                    else text.add(block);
                }
                if (!text.isEmpty()) {
                    nextStep();
                    event("user/message", message("user", "user", textBlocks(text))).put("surfaceOp", "append");
                }
            }
        }
        if (!calls.isEmpty()) throw new IOException("Cannot export unfinished tool calls");
        event("step/end", position());
        var data = object().put("turn", turn);
        data.putObject("reason").put("kind", "completed");
        event("turn/end", data);
        return events;
    }

    private void nextStep() throws IOException {
        if (!answered) return;
        if (!calls.isEmpty()) throw new IOException("Missing tool result before next step");
        event("step/end", position());
        step++;
        event("step/start", position());
        answered = false;
    }

    private void assistant(JsonNode content) throws IOException {
        var blocks = MAPPER.createArrayNode();
        for (var block : content) {
            switch (field(block, "type")) {
                case "text" -> blocks.addObject().put("type", "text").put("text", field(block, "text"));
                case "thinking" -> blocks.addObject().put("type", "reasoning").put("text", field(block, "thinking"));
                case "tool_use" -> {
                    if (!block.path("input").isObject()) throw new IOException("Expected a tool input object");
                    blocks.addObject().put("type", "tool-call").put("id", field(block, "id"))
                            .put("name", field(block, "name")).put("arguments", MAPPER.writeValueAsString(block.get("input")));
                }
                default -> throw new IOException("Unsupported assistant block");
            }
        }
        var message = message("assistant", "model", blocks);
        message.withObject("source").put("provider", "dsh-java").put("model", "transcript");
        var data = position();
        data.set("message", message);
        // Committed messages don't include timing information. Do not invent token events.
        data.putArray("stream");
        event("assistant/message", data).put("surfaceOp", "append");
        for (var block : blocks) {
            if (!"tool-call".equals(block.path("type").asText())) continue;
            String id = field(block, "id");
            if (calls.put(id, offset + events.size()) != null) throw new IOException("Duplicate tool call");
            event("tool/call", position().put("callId", id)
                    .put("name", field(block, "name")).put("arguments", field(block, "arguments")));
        }
    }

    private void result(JsonNode block) throws IOException {
        String id = field(block, "tool_use_id");
        Integer source = calls.remove(id);
        if (source == null) throw new IOException("Unmatched tool result");
        var message = message("tool", "tool", textBlocks(block.path("content")))
                .put("toolCallId", id).put("isError", block.path("is_error").asBoolean());
        message.withObject("source").put("callId", id);
        var data = position();
        data.set("message", message);
        event("tool/result", data).put("surfaceOp", "append").putArray("sourceEventSeqs").add(source);
    }

    private ObjectNode message(String role, String kind, ArrayNode content) {
        var message = object().put("role", role).put("id", UUID.randomUUID().toString());
        message.putObject("source").put("kind", kind);
        message.set("content", content);
        return message;
    }

    private ObjectNode position() {
        return object().put("turn", turn).put("step", step);
    }

    private ObjectNode event(String type, ObjectNode data) {
        var event = object().put("type", type).put("seq", offset + events.size()).put("time", written);
        event.set("data", data);
        events.add(event);
        return event;
    }

    private static ObjectNode object() {
        return MAPPER.createObjectNode();
    }
}
