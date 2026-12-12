package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.TreeMap;
import java.util.function.Consumer;

/** Decode one streamed chat completion. Multiple tool calls can be interleaved by index. */
final class ChatStream extends SseStream {
    private final TreeMap<Integer, Call> calls = new TreeMap<>();
    private final StringBuilder text = new StringBuilder();
    private String finish;

    ChatStream(Consumer<String> sink) {
        super(sink);
    }

    @Override
    boolean accept(String event, String data) throws Failure {
        if (data.strip().equals("[DONE]")) {
            complete();
            return true;
        }
        var frame = object(data);
        if (frame.hasNonNull("error") || "error".equals(event)) {
            String kind = frame.path("error").path("type").asText();
            throw switch (kind) {
                case "server_error", "rate_limit_error" -> new Failure("SERVER", true);
                case "authentication_error" -> new Failure("AUTH", false);
                default -> new Failure("PROVIDER_ERROR", false);
            };
        }
        JsonNode choices = frame.path("choices");
        if (!choices.isArray()) throw malformed();
        if (choices.isEmpty()) return false; // optional usage-only final frame
        if (finish != null || choices.size() != 1) throw malformed();
        var choice = choices.get(0);
        if (choice.has("index") && choice.path("index").asInt(-1) != 0) throw malformed();
        var delta = choice.path("delta");
        if (!delta.isObject()) throw malformed();
        if (delta.hasNonNull("refusal")) throw new Failure("REFUSED", false);
        if (delta.hasNonNull("content")) {
            String chunk = string(delta, "content");
            text.append(chunk);
            publish(chunk);
        }
        // Only text and function calls enter portable histories. Provider-specific
        // reasoning_content deltas must never be forwarded as user-visible text.
        if (delta.hasNonNull("tool_calls")) {
            if (!delta.path("tool_calls").isArray()) throw malformed();
            for (JsonNode update : delta.get("tool_calls")) {
                JsonNode index = update.path("index");
                if (!index.isIntegralNumber() || !index.canConvertToInt()
                        || index.intValue() < 0 || index.intValue() >= 128) throw malformed();
                calls.computeIfAbsent(index.intValue(), n -> new Call()).append(update);
            }
        }
        if (choice.hasNonNull("finish_reason")) finish = string(choice, "finish_reason");
        return false;
    }

    private void complete() throws Failure {
        if (finish == null) throw malformed();
        switch (finish) {
            case "length" -> throw new Failure("MAX_TOKENS", false);
            case "content_filter" -> throw new Failure("CONTENT_FILTER", false);
            case "tool_calls" -> { if (calls.isEmpty()) throw malformed(); }
            case "stop" -> { if (!calls.isEmpty()) throw malformed(); }
            default -> throw malformed();
        }
        if (!text.isEmpty()) content.addObject().put("type", "text").put("text", text.toString());
        var ids = new HashSet<String>();
        int expected = 0;
        for (var entry : calls.entrySet()) {
            Call call = entry.getValue();
            if (entry.getKey() != expected++ || call.id == null || call.id.isBlank()
                    || !ids.add(call.id) || call.name.toString().isBlank()) throw malformed();
            content.addObject().put("type", "tool_use").put("id", call.id).put("name", call.name.toString())
                    .set("input", object(call.arguments.toString()));
        }
        if (content.isEmpty()) throw new Failure("EMPTY_RESPONSE", true);
    }

    private static final class Call {
        private String id;
        private final StringBuilder name = new StringBuilder();
        private final StringBuilder arguments = new StringBuilder();

        void append(JsonNode delta) throws Failure {
            if (delta.hasNonNull("id")) {
                String nextId = string(delta, "id");
                if (id != null && !id.equals(nextId)) throw malformed();
                id = nextId;
            }
            if (delta.hasNonNull("type") && !"function".equals(string(delta, "type"))) throw malformed();
            JsonNode function = delta.path("function");
            if (!function.isObject()) throw malformed();
            if (function.hasNonNull("name")) name.append(string(function, "name"));
            if (function.hasNonNull("arguments")) arguments.append(string(function, "arguments"));
        }
    }
}
