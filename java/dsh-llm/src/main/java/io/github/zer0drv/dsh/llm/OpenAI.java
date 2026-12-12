package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Model;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Set;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Adapts the runtime's Messages blocks to an OpenAI-compatible Chat Completions endpoint. */
public final class OpenAI implements Model {
    public static final String DEFAULT_ROOT = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";
    private static final Set<String> IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif");

    private final URI endpoint;
    private final String key;
    private final String model;

    public OpenAI(String baseUrl, String apiKey, String model) {
        endpoint = endpoint(baseUrl == null || baseUrl.isBlank() ? DEFAULT_ROOT : baseUrl);
        key = apiKey == null ? "" : apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
    }

    private static URI endpoint(String root) {
        try {
            URI uri = URI.create(root);
            if (uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() <= 65535
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                String base = root.replaceFirst("/+$", "");
                if (uri.getRawPath().isBlank() || uri.getRawPath().matches("/+")) base += "/v1";
                return URI.create(base + "/chat/completions");
            }
        } catch (IllegalArgumentException ignored) {
            // A malformed URI can contain credentials. Never echo the URL.
        }
        throw new IllegalArgumentException("Invalid OPENAI_BASE_URL: expected an HTTP(S) API root");
    }

    @Override
    public ArrayNode complete(String system, ArrayNode messages, ArrayNode tools, Consumer<String> text)
            throws IOException, InterruptedException {
        return complete(system, messages, tools, text, 0);
    }

    @Override
    public ArrayNode complete(String system, ArrayNode messages, ArrayNode tools, Consumer<String> text, int maxTokens)
            throws IOException, InterruptedException {
        if (maxTokens < 0) throw new IllegalArgumentException("maxTokens must be nonnegative");
        if (key.isBlank() && "api.openai.com".equalsIgnoreCase(endpoint.getHost())) {
            throw new IOException("MISSING_CREDENTIAL: set OPENAI_API_KEY");
        }
        if (key.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IOException("INVALID_CREDENTIAL: check OPENAI_API_KEY");
        }
        var body = MAPPER.createObjectNode().put("model", model).put("stream", true);
        if (maxTokens > 0) body.put("max_completion_tokens", maxTokens);
        var history = body.putArray("messages");
        if (system != null && !system.isEmpty()) history.addObject().put("role", "system").put("content", system);
        for (var message : MessagesHistory.normalize(messages)) append(history, message);
        if (!tools.isEmpty()) {
            var functions = body.putArray("tools");
            for (var tool : tools) {
                if (!tool.path("input_schema").isObject()) throw invalid();
                var function = functions.addObject().put("type", "function").putObject("function");
                function.put("name", required(tool, "name")).put("description", tool.path("description").asText(""));
                function.set("parameters", tool.get("input_schema"));
            }
        }
        var request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMinutes(5))
                .header("content-type", "application/json")
                .header("accept", "text/event-stream");
        if (!key.isEmpty()) request.header("Authorization", "Bearer " + key);
        var post = request.POST(HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(body))).build();
        return SseStream.post("Chat Completions", post, () -> new ChatStream(text));
    }

    private static void append(ArrayNode history, JsonNode message) throws IOException {
        String role = required(message, "role");
        if (!Set.of("user", "assistant", "system").contains(role)) throw invalid();
        JsonNode blocks = message.path("content");
        if (blocks.isTextual()) {
            history.addObject().put("role", role).put("content", blocks.textValue());
            return;
        }
        if (!blocks.isArray()) throw invalid();
        switch (role) {
            case "user" -> appendUser(history, blocks);
            case "assistant" -> appendAssistant(history, blocks);
            case "system" -> history.addObject().put("role", role).put("content", textOnly(blocks));
        }
    }

    private static void appendAssistant(ArrayNode history, JsonNode blocks) throws IOException {
        StringBuilder text = new StringBuilder();
        var calls = MAPPER.createArrayNode();
        for (var block : blocks) {
            switch (required(block, "type")) {
                case "text" -> text.append(required(block, "text"));
                case "tool_use" -> {
                    if (!block.path("input").isObject()) throw invalid();
                    var call = calls.addObject().put("type", "function").put("id", required(block, "id"));
                    call.putObject("function").put("name", required(block, "name"))
                            .put("arguments", MAPPER.writeValueAsString(block.get("input")));
                }
                case "thinking", "redacted_thinking" -> {
                    // Message signatures and private reasoning belong to the originating provider.
                }
                default -> throw invalid();
            }
        }
        if (text.isEmpty() && calls.isEmpty()) return;
        var output = history.addObject().put("role", "assistant");
        if (text.isEmpty()) output.putNull("content");
        else output.put("content", text.toString());
        if (!calls.isEmpty()) output.set("tool_calls", calls);
    }

    private static void appendUser(ArrayNode history, JsonNode blocks) throws IOException {
        var parts = MAPPER.createArrayNode();
        boolean image = false;
        for (var block : blocks) {
            switch (required(block, "type")) {
                case "text" -> parts.addObject().put("type", "text").put("text", required(block, "text"));
                case "tool_result" -> {
                    String result = textOnly(block.path("content"));
                    if (block.path("is_error").asBoolean()) result = "Tool error: " + result;
                    history.addObject().put("role", "tool").put("tool_call_id", required(block, "tool_use_id"))
                            .put("content", result);
                }
                case "image" -> {
                    JsonNode source = block.path("source");
                    String media = required(source, "media_type");
                    if (!"base64".equals(required(source, "type")) || !IMAGE_TYPES.contains(media)) throw invalid();
                    String url = "data:" + media + ";base64," + required(source, "data");
                    parts.addObject().put("type", "image_url").putObject("image_url").put("url", url);
                    image = true;
                }
                default -> throw invalid();
            }
        }
        if (parts.isEmpty()) return;
        ObjectNode user = history.addObject().put("role", "user");
        if (image) user.set("content", parts);
        else user.put("content", textOnly(parts));
    }

    private static String textOnly(JsonNode value) throws IOException {
        if (value.isTextual()) return value.textValue();
        if (!value.isArray()) throw invalid();
        var text = new StringBuilder();
        for (var part : value) {
            if (!"text".equals(required(part, "type"))) throw invalid();
            text.append(required(part, "text"));
        }
        return text.toString();
    }

    private static String required(JsonNode block, String key) throws IOException {
        if (!block.path(key).isTextual()) throw invalid();
        return block.get(key).textValue();
    }

    private static IOException invalid() {
        return new IOException("Chat Completions: unsupported message block or tool declaration");
    }
}
