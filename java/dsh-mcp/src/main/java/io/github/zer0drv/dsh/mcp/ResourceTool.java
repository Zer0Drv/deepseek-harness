package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** URI strings are always passed to the chosen server, never opened by the Java host. */
record ResourceTool(McpTransport transport, String server, String name, String description, String method,
                    String field) implements Tool {
    static List<Tool> forServer(McpTransport connection, String server) {
        return List.of(
                new ResourceTool(connection, server, "list_mcp_resources",
                        "List a page of MCP resources.", "resources/list", "resources"),
                new ResourceTool(connection, server, "list_mcp_resource_templates",
                        "List a page of parameterized MCP resource URIs.", "resources/templates/list", "resourceTemplates"),
                new ResourceTool(connection, server, "read_mcp_resource",
                        "Read a listed resource URI or expanded template.", "resources/read", "contents")
        );
    }

    private boolean reading() {
        return "resources/read".equals(method);
    }

    @Override
    public ObjectNode schema() {
        var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        var required = schema.putArray("required").add("server");
        var properties = schema.putObject("properties");
        properties.putObject("server").put("type", "string").putArray("enum").add(server);
        properties.putObject(reading() ? "uri" : "cursor").put("type", "string");
        if (reading()) required.add("uri");
        return schema;
    }

    @Override
    public String execute(ObjectNode input) throws IOException, InterruptedException {
        var key = reading() ? "uri" : "cursor";
        if (!server.equals(input.path("server").textValue()) || input.size() != (input.has(key) ? 2 : 1)) {
            throw new IllegalArgumentException("Invalid parameters for MCP server " + server);
        }
        var params = MAPPER.createObjectNode();
        if (reading() || input.has(key)) {
            String value = input.path(key).textValue();
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing MCP " + key);
            params.put(key, value);
        }
        var result = transport.request(method, params, Duration.ofSeconds(60));
        if (!result.path(field).isArray()) throw new IOException("Invalid " + method + " response");
        var value = MAPPER.createObjectNode().put("server", server);
        value.set(field, result.get(field));
        if (!reading() && result.path("nextCursor").isTextual()) value.set("nextCursor", result.get("nextCursor"));
        return value.toString();
    }
}
