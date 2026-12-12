package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.security.Workspace;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** One trusted local language server per workspace, started on the first valid request. */
public final class LspTool implements Tool, AutoCloseable {
    private static final Map<String, String> METHODS = Map.of(
            "goToDefinition", "definition", "findReferences", "references",
            "goToImplementation", "implementation", "hover", "hover", "documentSymbol", "documentSymbol",
            "diagnostics", "diagnostic");
    private static final Set<String> FIELDS = Set.of("operation", "file_path", "line", "character");
    private final List<String> command;
    private final Workspace workspace;
    private final Duration timeout;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile LspConnection connection;
    private volatile boolean closed;

    public LspTool(List<String> command, Path cwd) {
        this(command, cwd, Duration.ofSeconds(60));
    }

    LspTool(List<String> command, Path cwd, Duration timeout) {
        this.command = List.copyOf(command);
        if (command.isEmpty() || command.getFirst().isBlank()) throw new IllegalArgumentException("Missing LSP command");
        workspace = new Workspace(cwd, "read-only", null);
        this.timeout = timeout;
    }

    @Override public String name() { return "lsp"; }

    @Override public String description() {
        return "Navigate source or read diagnostics using a trusted local language server. Supply one-based UTF-16 line and character "
                + "except for documentSymbol and diagnostics. findReferences includes the declaration.";
    }

    @Override public ObjectNode schema() {
        var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("operation").add("file_path");
        var fields = schema.putObject("properties");
        fields.putObject("file_path").put("type", "string");
        var operations = fields.putObject("operation").put("type", "string").putArray("enum");
        METHODS.keySet().stream().sorted().forEach(operations::add);
        for (String coord : List.of("line", "character")) {
            fields.putObject(coord).put("type", "integer").put("minimum", 1);
        }
        return schema;
    }

    @Override public String execute(ObjectNode input) throws Exception {
        if (closed) throw new IllegalStateException("LSP tool closed");
        for (var entry : input.properties()) {
            if (!FIELDS.contains(entry.getKey())) throw new IllegalArgumentException("Unknown LSP parameter");
        }
        String method = METHODS.get(input.path("operation").asText());
        if (method == null) throw new IllegalArgumentException("Unsupported LSP operation");
        if (!input.path("file_path").isTextual()) throw new IllegalArgumentException("Expected file_path");
        Path file = workspace.resolve(input.get("file_path").textValue(), false);
        var params = MAPPER.createObjectNode();
        params.putObject("textDocument").put("uri", file.toUri().toASCIIString());
        if (!method.equals("documentSymbol") && !method.equals("diagnostic")) {
            params.putObject("position").put("line", position(input, "line")).put("character", position(input, "character"));
        }
        if (method.equals("references")) params.putObject("context").put("includeDeclaration", true);
        long deadline = System.nanoTime() + timeout.toNanos();
        if (!lock.tryLock(timeout.toNanos(), NANOSECONDS)) throw new TimeoutException("LSP queue timeout");
        try {
            if (closed) throw new IllegalStateException("LSP tool closed");
            var text = TextFiles.load(workspace.resolve(file.toString(), false));
            if (method.equals("diagnostic") && connection != null && connection.pushOnly()) {
                connection.abort();
                connection = null;
            }
            if (connection == null || !connection.alive()) {
                connection = new LspConnection(command, workspace.root());
            }
            if (closed) throw new IllegalStateException("LSP tool closed");
            LspConnection server = connection;
            var transaction = new FutureTask<>(() -> query(server, method, file, text, params));
            Thread.ofVirtual().name("lsp-request").start(transaction);
            try {
                return transaction.get(deadline - System.nanoTime(), NANOSECONDS);
            } catch (TimeoutException | InterruptedException | ExecutionException failure) {
                transaction.cancel(true);
                server.abort();
                connection = null;
                if (failure instanceof ExecutionException && failure.getCause() instanceof Exception problem) throw problem;
                if (failure instanceof TimeoutException) throw new TimeoutException("LSP request timed out");
                throw failure;
            }
        } finally {
            if (closed && connection != null) connection.abort();
            lock.unlock();
        }
    }

    private static int position(ObjectNode input, String name) {
        var value = input.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) {
            throw new IllegalArgumentException(name + " must be a positive integer");
        }
        return value.intValue() - 1;
    }

    private String query(LspConnection server, String method, Path file, String text, ObjectNode params)
            throws IOException {
        JsonNode capabilities = server.capabilities(workspace.root());
        var sync = capabilities.path("textDocumentSync");
        if (!(sync.asInt() == 1 || sync.asInt() == 2 || sync.path("openClose").asBoolean())) {
            throw new IOException("LSP server must support document open and close");
        }
        var provider = capabilities.path(method + "Provider");
        if (!method.equals("diagnostic") && !provider.isObject() && !provider.asBoolean()) {
            throw new IOException("LSP provider unavailable: " + method);
        }
        var open = MAPPER.createObjectNode();
        open.putObject("textDocument").put("uri", file.toUri().toASCIIString()).put("languageId", language(file))
                .put("version", 1).put("text", text);
        server.notifyServer("textDocument/didOpen", open);
        try {
            var result = method.equals("diagnostic") ? server.diagnostics(params)
                    : server.request("textDocument/" + method, params);
            return render(method, file, result);
        } finally {
            server.notifyServer("textDocument/didClose",
                    MAPPER.createObjectNode().set("textDocument", params.path("textDocument")));
        }
    }

    private static String language(Path file) {
        String name = file.getFileName().toString();
        return switch (name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)) {
            case "ts", "mts", "cts" -> "typescript";
            case "tsx" -> "typescriptreact";
            case "js", "mjs", "cjs" -> "javascript";
            case "jsx" -> "javascriptreact";
            case "py" -> "python";
            case "rs" -> "rust";
            case "kt" -> "kotlin";
            case "h", "cc", "hpp" -> "cpp";
            case "cs" -> "csharp";
            case "rb" -> "ruby";
            case "sh" -> "shellscript";
            case "md" -> "markdown";
            default -> name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        };
    }

    private String render(String method, Path file, JsonNode result) throws IOException {
        var text = new StringBuilder();
        if (method.equals("diagnostic")) {
            if (result.isEmpty()) return "No diagnostics.";
            String relative = workspace.root().relativize(file).toString().replace('\\', '/');
            int count = 0;
            for (var item : result) {
                if (++count > 100 || text.length() >= 16_000) {
                    text.append("[truncated]");
                    break;
                }
                var line = item.at("/range/start/line");
                var column = item.at("/range/start/character");
                if (!line.isIntegralNumber() || !line.canConvertToInt() || line.intValue() < 0
                        || !column.isIntegralNumber() || !column.canConvertToInt() || column.intValue() < 0
                        || !item.path("message").isTextual()) {
                    throw new IOException("Malformed LSP diagnostic");
                }
                String severity = switch (item.path("severity").asInt()) {
                    case 1 -> "error";
                    case 2 -> "warning";
                    case 3 -> "info";
                    case 4 -> "hint";
                    default -> "diagnostic";
                };
                text.append(relative).append(':').append(line.longValue() + 1).append(':')
                        .append(column.longValue() + 1).append(' ').append(severity)
                        .append(' ').append(item.get("message").textValue()).append('\n');
            }
        } else if (method.equals("hover")) {
            var contents = result.path("contents");
            if (!contents.isArray()) contents = MAPPER.createArrayNode().add(contents);
            for (var part : contents) {
                if (part.isTextual()) text.append(part.textValue()).append('\n');
                else if (part.path("value").isTextual()) text.append(part.get("value").textValue()).append('\n');
            }
            if (text.isEmpty()) return "No hover information.";
        } else {
            var items = new ArrayDeque<JsonNode>();
            if (result.isArray()) result.forEach(items::add);
            else if (!result.isNull()) items.add(result);
            int remaining = 100;
            while (!items.isEmpty() && remaining-- > 0 && text.length() < 16_000) {
                var item = items.remove();
                if (item.path("children").isArray()) item.get("children").forEach(items::add);
                var location = item.has("location") ? item.path("location") : item;
                var uri = location.has("targetUri") ? location.get("targetUri") : location.path("uri");
                Path target = file;
                if (uri.isTextual()) {
                    try {
                        URI address = URI.create(uri.textValue());
                        if (!"file".equalsIgnoreCase(address.getScheme()) || address.getAuthority() != null) continue;
                        target = workspace.resolve(Path.of(address).toString(), false);
                    } catch (IllegalArgumentException | SecurityException | IOException ignored) {
                        continue; // Never display paths to excluded files.
                    }
                } else if (!method.equals("documentSymbol")) continue;
                var range = location.has("targetSelectionRange") ? location.get("targetSelectionRange")
                        : location.has("selectionRange") ? location.get("selectionRange") : location.path("range");
                var start = range.path("start");
                int line = start.path("line").asInt(-1), column = start.path("character").asInt(-1);
                if (line < 0 || column < 0) continue;
                text.append(workspace.root().relativize(target).toString().replace('\\', '/'))
                        .append(':').append(line + 1L).append(':').append(column + 1L);
                if (item.path("name").isTextual()) text.append(' ').append(item.get("name").textValue());
                text.append('\n');
            }
            if (!items.isEmpty()) text.append("[truncated]");
            if (text.isEmpty()) return "No results.";
        }
        if (text.length() <= 16_000) return text.toString().stripTrailing();
        int end = Character.isHighSurrogate(text.charAt(15979)) ? 15979 : 15980;
        return text.substring(0, end) + "\n[truncated]";
    }

    @Override public void close() {
        closed = true;
        if (!lock.tryLock()) {
            var current = connection;
            if (current != null) current.abort();
            return;
        }
        try {
            var server = connection;
            if (server == null || !server.alive()) return;
            var stop = new FutureTask<Void>(() -> { server.shutdown(); return null; });
            Thread.ofVirtual().name("lsp-stop").start(stop);
            try {
                stop.get(1_000, MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException ignored) {
                // A non-responsive server is forcibly stopped below.
            } finally {
                stop.cancel(true);
                server.abort();
            }
        } finally {
            lock.unlock();
        }
    }
}
