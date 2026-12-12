package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.StringJoiner;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** An explicitly configured stdio or Streamable HTTP MCP connection. */
public final class McpClient implements AutoCloseable {
    private static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    private final McpTransport transport;
    private final String namespace;
    private final boolean supportsTools;
    private final boolean supportsResources;
    private volatile List<Tool> tools;

    public McpClient(List<String> command, Path cwd) throws IOException, InterruptedException {
        this("local", command, cwd);
    }

    public McpClient(String namespace, List<String> command, Path cwd) throws IOException, InterruptedException {
        this(validateNamespace(namespace), open(command, cwd));
    }

    public McpClient(URI endpoint) throws IOException, InterruptedException {
        this("remote", endpoint);
    }

    public McpClient(String namespace, URI endpoint) throws IOException, InterruptedException {
        this(validateNamespace(namespace), new HttpTransport(endpoint));
    }

    private static String validateNamespace(String namespace) {
        if (namespace == null || !namespace.matches("[A-Za-z0-9_-]{1,32}")) {
            throw new IllegalArgumentException("Invalid MCP server namespace");
        }
        return namespace;
    }

    private static McpTransport open(List<String> command, Path cwd) throws IOException {
        if (command.isEmpty() || command.getFirst().isBlank()) {
            throw new IllegalArgumentException("MCP command must specify an executable");
        }
        return new StdioTransport(command, cwd);
    }

    private McpClient(String namespace, McpTransport transport) throws IOException, InterruptedException {
        this.namespace = namespace;
        this.transport = transport;
        try {
            var hello = MAPPER.createObjectNode().put("protocolVersion", VERSIONS.getFirst());
            hello.putObject("clientInfo").put("name", "dsh-java").put("version", "0.2.0-SNAPSHOT");
            hello.putObject("capabilities");
            var reply = transport.request("initialize", hello, Duration.ofSeconds(15));
            if (!VERSIONS.contains(reply.path("protocolVersion").asText())) {
                throw new IOException("Unsupported MCP protocol version");
            }
            transport.notify("notifications/initialized", MAPPER.createObjectNode());
            supportsTools = reply.path("capabilities").has("tools");
            supportsResources = reply.path("capabilities").has("resources");
            refresh();
        } catch (IOException | InterruptedException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    /** Publish only after all pages have arrived and validated successfully. */
    public synchronized void refresh() throws IOException, InterruptedException {
        var next = new ArrayList<Tool>();
        if (supportsTools) next.addAll(discover(namespace));
        if (supportsResources) next.addAll(ResourceTool.forServer(transport, namespace));
        tools = List.copyOf(next);
    }

    /** Snapshot of the last successful discovery. */
    public List<Tool> tools() {
        return tools;
    }

    private List<Tool> discover(String namespace) throws IOException, InterruptedException {
        var found = new ArrayList<Tool>();
        var names = new HashSet<String>();
        var cursors = new HashSet<String>();
        var params = MAPPER.createObjectNode();
        for (int page = 0; page < 100; page++) {
            var result = transport.request("tools/list", params, Duration.ofSeconds(15));
            if (!result.path("tools").isArray()) throw new IOException("Invalid MCP tool list");
            for (var entry : result.get("tools")) {
                if (!entry.path("name").isTextual() || entry.get("name").textValue().isBlank()
                        || !(entry.path("inputSchema") instanceof ObjectNode schema)
                        || !"object".equals(schema.path("type").asText())) {
                    throw new IOException("Invalid MCP tool definition");
                }
                String raw = entry.get("name").textValue();
                String name = publicName(namespace, raw);
                if (!names.add(name)) throw new IOException("Duplicate MCP tool: " + name);
                found.add(new RemoteTool(transport, name, raw, entry.path("description").asText(raw), schema));
            }
            if (!result.hasNonNull("nextCursor")) return List.copyOf(found);
            String cursor = result.get("nextCursor").textValue();
            if (cursor == null || cursor.isEmpty() || !cursors.add(cursor)) {
                throw new IOException("Invalid MCP tool cursor");
            }
            params.put("cursor", cursor);
        }
        throw new IOException("Too many MCP tool pages");
    }

    /** Match dsh-mcp-client's stable naming and collision suffix. Never derive the wire name from this. */
    static String publicName(String namespace, String raw) {
        String joined = "mcp__" + namespace + "__" + raw;
        if (joined.length() <= 64 && joined.matches("[A-Za-z0-9_-]+")) return joined;
        var prefix = new StringBuilder();
        // Upstream's non-Unicode JS regular expression replaces each UTF-16 code unit.
        for (int i = 0; i < Math.min(51, joined.length()); i++) {
            char c = joined.charAt(i);
            boolean valid = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-';
            prefix.append(valid ? c : '_');
        }
        try {
            byte[] identity = (namespace + "\0" + raw).getBytes(StandardCharsets.UTF_8);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity);
            return prefix + "_" + HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private record RemoteTool(McpTransport transport, String name, String raw, String description,
                              ObjectNode schema) implements Tool {
        @Override
        public ObjectNode schema() {
            return schema.deepCopy();
        }

        @Override
        public String execute(ObjectNode input) throws IOException, InterruptedException {
            var params = MAPPER.createObjectNode().put("name", raw);
            params.set("arguments", input);
            JsonNode result = transport.request("tools/call", params, Duration.ofSeconds(60));
            if (!result.path("content").isArray()) throw new IOException("Invalid MCP tool content");
            var text = new StringJoiner("\n");
            for (var block : result.get("content")) {
                switch (block.path("type").asText()) {
                    case "text" -> text.add(block.path("text").asText());
                    case "resource_link" -> text.add(block.path("name").asText() + " " + block.path("uri").asText());
                    default -> text.add("[Unsupported MCP block: " + block.path("type").asText() + "]");
                }
            }
            if (text.length() == 0 && result.has("structuredContent")) {
                text.add(result.get("structuredContent").toString());
            }
            if (result.path("isError").asBoolean()) throw new IOException("MCP " + name + " failed: " + text);
            return text.toString();
        }
    }

    @Override
    public void close() {
        transport.close();
    }
}
