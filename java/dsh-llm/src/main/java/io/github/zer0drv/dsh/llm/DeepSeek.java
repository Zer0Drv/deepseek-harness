package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.github.zer0drv.dsh.core.Model;
import io.github.zer0drv.dsh.llm.SseStream.Failure;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Stateless DeepSeek Messages adapter. Each attempt owns a fresh stream decoder. */
public final class DeepSeek implements Model {
    public static final String DEFAULT_ROOT = "https://api.deepseek.com/anthropic";
    public static final String DEFAULT_MODEL = "deepseek-flash";
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String effort;

    public DeepSeek(String baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, "high");
    }

    public DeepSeek(String baseUrl, String apiKey, String model, String effort) {
        this.endpoint = endpoint(baseUrl == null || baseUrl.isBlank() ? DEFAULT_ROOT : baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
        if (effort == null || !Set.of("off", "low", "high", "max").contains(effort)) {
            throw new IllegalArgumentException("UNSUPPORTED_REASONING_EFFORT: choose off, low, high or max");
        }
        this.effort = effort;
    }

    private static URI endpoint(String root) {
        try {
            URI uri = URI.create(root);
            if (uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                String base = root.replaceFirst("/+$", "");
                return URI.create(base + (base.endsWith("/v1") ? "" : "/v1") + "/messages");
            }
        } catch (IllegalArgumentException ignored) {
            // URI parsing errors may include user info. Do not expose the rejected value.
        }
        throw new IllegalArgumentException("Invalid DEEPSEEK_BASE_URL: expected an HTTP(S) API root");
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
        HttpRequest request = request(system, messages, tools, maxTokens);
        return SseStream.post("DeepSeek Messages", request, () -> new MessagesStream(text));
    }

    private HttpRequest request(String system, ArrayNode messages, ArrayNode tools, int maxTokens) throws IOException {
        if (apiKey.isBlank() && "api.deepseek.com".equalsIgnoreCase(endpoint.getHost())) {
            throw new Failure("MISSING_CREDENTIAL: set DEEPSEEK_API_KEY", false);
        }
        if (apiKey.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new Failure("INVALID_CREDENTIAL: check DEEPSEEK_API_KEY", false);
        }
        var body = MAPPER.createObjectNode().put("model", model).put("stream", true)
                .put("max_tokens", maxTokens == 0 ? 256_000 : maxTokens);
        body.putObject("thinking").put("type", "off".equals(effort) ? "disabled" : "enabled");
        if (!"off".equals(effort)) body.putObject("output_config").put("effort", effort);
        if (system != null && !system.isEmpty()) body.put("system", system);
        if (!tools.isEmpty()) body.set("tools", tools);
        body.set("messages", MessagesHistory.normalize(messages));
        var builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMinutes(5))
                .header("content-type", "application/json")
                .header("accept", "text/event-stream")
                .header("anthropic-version", "2023-06-01");
        if (!apiKey.isEmpty()) builder.header("x-api-key", apiKey);
        Set<String> features = new LinkedHashSet<>();
        for (JsonNode message : messages) collectFeatures(message.path("content"), features);
        if (!features.isEmpty()) builder.header("anthropic-beta", String.join(",", features));
        return builder.POST(HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(body))).build();
    }

    // Inspect the actual Messages blocks only. A tool's JSON input may itself contain "type".
    private static void collectFeatures(JsonNode blocks, Set<String> features) {
        if (!blocks.isArray()) return;
        for (var block : blocks) {
            switch (block.path("type").asText()) {
                case "image" -> {
                    if ("file".equals(block.at("/source/type").asText())) features.add("files-api-2025-04-14");
                }
                case "tool_result" -> collectFeatures(block.path("content"), features);
                case "tool_addition", "tool_removal" -> features.add("mid-conversation-tool-changes-2026-07-01");
            }
        }
    }
}
