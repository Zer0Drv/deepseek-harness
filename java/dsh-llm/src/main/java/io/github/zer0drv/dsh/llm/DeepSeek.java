package io.github.zer0drv.dsh.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Model;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Stateless DeepSeek Messages adapter. Each attempt owns a fresh stream decoder. */
public final class DeepSeek implements Model {
    public static final String DEFAULT_ROOT = "https://api.deepseek.com/anthropic";
    public static final String DEFAULT_MODEL = "deepseek-flash";
    private static final int ATTEMPTS = 3;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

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
        HttpRequest request = request(system, messages, tools);
        for (int attempt = 1; ; attempt++) {
            MessagesStream stream = new MessagesStream(text);
            Failure failure;
            try {
                HttpResponse<java.io.InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (var body = response.body()) {
                    int status = response.statusCode();
                    if (status < 200 || status >= 300) {
                        String wait = response.headers().firstValue("retry-after").orElse("");
                        throw Failure.http(status, retryMillis(wait));
                    }
                    return stream.read(body, Duration.ofMinutes(5));
                }
            } catch (Failure e) {
                failure = e;
            } catch (IOException e) {
                failure = new Failure(e instanceof HttpTimeoutException ? "TIMEOUT" : "TRANSPORT", true);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            // Once text has reached a caller, a replay would duplicate visible output.
            if (stream.published() || attempt == ATTEMPTS || !failure.retryable || failure.retryMillis > 60_000) {
                throw failure;
            }
            Thread.sleep(Math.max(200L << (attempt - 1), failure.retryMillis));
        }
    }

    private HttpRequest request(String system, ArrayNode messages, ArrayNode tools) throws IOException {
        if (apiKey.isBlank() && "api.deepseek.com".equalsIgnoreCase(endpoint.getHost())) {
            throw new Failure("MISSING_CREDENTIAL: set DEEPSEEK_API_KEY", false);
        }
        if (apiKey.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new Failure("INVALID_CREDENTIAL: check DEEPSEEK_API_KEY", false);
        }
        var body = MAPPER.createObjectNode().put("model", model).put("stream", true).put("max_tokens", 256_000);
        body.putObject("thinking").put("type", "off".equals(effort) ? "disabled" : "enabled");
        if (!"off".equals(effort)) body.putObject("output_config").put("effort", effort);
        if (system != null && !system.isEmpty()) body.put("system", system);
        if (!tools.isEmpty()) body.set("tools", tools);
        body.set("messages", history(messages));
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

    /** Keep persisted input immutable while validating call/result adjacency for the wire. */
    private static ArrayNode history(ArrayNode messages) throws Failure {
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

    private static long retryMillis(String value) {
        if (value.isEmpty()) return 0;
        if (value.matches("[0-9]+(\\.[0-9]+)?")) return (long) Math.ceil(Double.parseDouble(value) * 1000);
        try {
            var date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            return Math.max(0, date.toInstant().toEpochMilli() - System.currentTimeMillis());
        } catch (DateTimeParseException | ArithmeticException ignored) {
            return 0;
        }
    }

    /** Never surface a server-supplied error body, which could echo the request or credentials. */
    static final class Failure extends IOException {
        final boolean retryable;
        final long retryMillis;

        Failure(String code, boolean retryable) {
            this(code, retryable, 0);
        }

        Failure(String code, boolean retryable, long retryMillis) {
            super("DeepSeek Messages: " + code);
            this.retryable = retryable;
            this.retryMillis = retryMillis;
        }

        static Failure http(int status, long retryMillis) {
            String code = switch (status) {
                case 401, 403 -> "AUTH";
                case 402 -> "QUOTA";
                case 429 -> "RATE_LIMIT";
                case 400, 413 -> "INVALID_REQUEST";
                default -> status >= 500 ? "SERVER" : "HTTP_" + status;
            };
            return new Failure(code + " (HTTP " + status + ")", status >= 500 || status == 429 || status == 408, retryMillis);
        }
    }
}
