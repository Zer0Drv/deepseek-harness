package io.github.zer0drv.dsh.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;

interface McpTransport extends AutoCloseable {
    int MAX_FRAME = 4 * 1024 * 1024;

    JsonNode request(String method, ObjectNode params, Duration timeout) throws IOException, InterruptedException;
    void notify(String method, ObjectNode params) throws IOException, InterruptedException;
    @Override void close();

    static JsonNode result(String method, JsonNode frame) throws IOException {
        if (frame.has("error")) {
            var error = frame.get("error");
            throw new IOException("MCP " + method + " failed (" + error.path("code").asInt()
                    + "): " + error.path("message").asText());
        }
        if (!frame.path("result").isObject()) throw new IOException("Invalid MCP result for " + method);
        return frame.get("result");
    }
}
