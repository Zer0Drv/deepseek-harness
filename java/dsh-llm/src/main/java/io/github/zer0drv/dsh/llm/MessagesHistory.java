package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.llm.SseStream.Failure;

import java.util.HashSet;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

final class MessagesHistory {
    private MessagesHistory() {}

    /** Keep persisted input immutable while validating call/result adjacency for the wire. */
    static ArrayNode normalize(ArrayNode messages) throws Failure {
        var result = MAPPER.createArrayNode();
        var pending = new HashSet<String>();
        for (JsonNode message : messages) {
            boolean assistant = "assistant".equals(message.path("role").asText());
            var content = message.path("content");
            if (content.isArray() && (assistant || "user".equals(message.path("role").asText()))) {
                if (assistant && !pending.isEmpty()) throw unresolved();
                ObjectNode copy = result.addObject().put("role", assistant ? "assistant" : "user");
                var blocks = copy.putArray("content");
                if (!assistant) {
                    for (var block : content) {
                        if (!"tool_result".equals(block.path("type").asText())) continue;
                        if (!pending.remove(block.path("tool_use_id").textValue())) throw unresolved();
                        blocks.add(block);
                    }
                    if (!pending.isEmpty()) throw unresolved();
                }
                for (var block : content) {
                    String type = block.path("type").asText();
                    if (assistant && "text".equals(type) && block.path("text").asText().isEmpty()) continue;
                    if (!assistant && "tool_result".equals(type)) continue;
                    if (assistant && "tool_use".equals(type)) {
                        String id = block.path("id").textValue();
                        if (id == null || id.isBlank() || !pending.add(id)) throw unresolved();
                    }
                    blocks.add(block);
                }
                if (assistant && blocks.isEmpty()) result.remove(result.size() - 1);
            } else {
                if (!pending.isEmpty()) throw unresolved();
                result.add(message);
            }
        }
        if (!pending.isEmpty()) throw unresolved();
        return result;
    }

    private static Failure unresolved() {
        return new Failure("INVALID_REQUEST: unmatched tool calls or results", false);
    }
}
