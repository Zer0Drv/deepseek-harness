package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Synchronous stdio connection. LspTool serializes complete open/query/close transactions. */
final class LspConnection {
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private final Process child;
    private final InputStream input;
    private final OutputStream output;
    private int nextId;
    private JsonNode capabilities;

    LspConnection(List<String> command, Path root) throws IOException {
        var builder = new ProcessBuilder(command).directory(root.toFile());
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("LANG", "C.UTF-8");
        child = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        input = new BufferedInputStream(child.getInputStream());
        output = child.getOutputStream();
    }

    boolean alive() { return child.isAlive(); }

    void abort() {
        if (!alive()) return;
        child.descendants().forEach(ProcessHandle::destroyForcibly);
        child.toHandle().destroyForcibly();
    }

    void shutdown() throws IOException, InterruptedException {
        request("shutdown", MAPPER.nullNode());
        notifyServer("exit", MAPPER.nullNode());
        child.waitFor(500, TimeUnit.MILLISECONDS);
    }

    JsonNode capabilities(Path root) throws IOException {
        if (capabilities != null) return capabilities;
        String uri = root.toUri().toASCIIString();
        var init = MAPPER.createObjectNode().put("processId", ProcessHandle.current().pid()).put("rootUri", uri);
        init.putArray("workspaceFolders").addObject().put("uri", uri).put("name", "workspace");
        var supported = init.putObject("capabilities");
        supported.putObject("general").putArray("positionEncodings").add("utf-16");
        var document = supported.putObject("textDocument");
        document.putObject("diagnostic").put("relatedDocumentSupport", false);
        document.putObject("publishDiagnostics").put("versionSupport", true);
        document.putObject("definition").put("linkSupport", true);
        document.putObject("implementation").put("linkSupport", true);
        document.putObject("documentSymbol").put("hierarchicalDocumentSymbolSupport", true);
        document.putObject("hover").putArray("contentFormat").add("plaintext").add("markdown");
        var result = request("initialize", init).path("capabilities");
        if (!result.isObject() || !"utf-16".equals(result.path("positionEncoding").asText("utf-16"))) {
            throw new IOException("LSP requires UTF-16 positions");
        }
        notifyServer("initialized", MAPPER.createObjectNode());
        capabilities = result;
        return result;
    }

    boolean pushOnly() {
        return capabilities != null && !canPullDiagnostics();
    }

    private boolean canPullDiagnostics() {
        var provider = capabilities.path("diagnosticProvider");
        return provider.isObject() || provider.asBoolean();
    }

    JsonNode diagnostics(ObjectNode params) throws IOException {
        if (canPullDiagnostics()) {
            var identifier = capabilities.at("/diagnosticProvider/identifier");
            if (identifier.isTextual()) params.set("identifier", identifier);
            var report = request("textDocument/diagnostic", params);
            if (!"full".equals(report.path("kind").asText()) || !report.path("items").isArray()) {
                throw new IOException("Expected a full LSP diagnostic report");
            }
            return report.get("items");
        }

        // Push-only queries always use a newly opened connection so that an
        // unversioned report from a previous didOpen cannot be reused.
        String uri = params.at("/textDocument/uri").textValue();
        while (true) {
            var frame = read(input);
            if (frame.has("id")) {
                if (!frame.has("method")) throw new IOException("Unexpected LSP response");
                respond(frame);
                continue;
            }
            if (!"textDocument/publishDiagnostics".equals(frame.path("method").asText())) continue;
            var payload = frame.path("params");
            if (!uri.equals(payload.path("uri").textValue())) continue;
            var version = payload.path("version");
            if (!version.isMissingNode() && (!version.isIntegralNumber() || !version.canConvertToInt()
                    || version.intValue() != 1)) continue;
            if (!payload.path("diagnostics").isArray()) throw new IOException("Invalid published diagnostics");
            return payload.get("diagnostics");
        }
    }

    void notifyServer(String method, JsonNode params) throws IOException {
        send(envelope().put("method", method).set("params", params));
    }

    JsonNode request(String method, JsonNode params) throws IOException {
        int id = ++nextId;
        send(envelope().put("id", id).put("method", method).set("params", params));
        while (true) {
            JsonNode frame = read(input);
            if (frame.has("method")) {
                if (frame.has("id")) respond(frame);
                continue; // Ignore diagnostics, status and progress notifications.
            }
            var responseId = frame.path("id");
            if (!responseId.isIntegralNumber() || !responseId.canConvertToInt() || responseId.intValue() != id) {
                throw new IOException("Unexpected LSP response id");
            }
            if (frame.has("error")) {
                throw new IOException("LSP " + method + " failed (" + frame.path("error").path("code").asInt() + ")");
            }
            if (!frame.has("result")) throw new IOException("Missing LSP result");
            return frame.get("result");
        }
    }

    private void respond(JsonNode message) throws IOException {
        var reply = envelope();
        reply.set("id", message.get("id"));
        switch (message.path("method").asText()) {
            case "workspace/configuration" -> {
                var result = reply.putArray("result");
                for (var ignored : message.path("params").path("items")) result.addNull();
            }
            case "workspace/applyEdit" -> reply.putObject("result").put("applied", false);
            case "window/workDoneProgress/create" -> reply.putNull("result");
            default -> reply.putObject("error").put("code", -32601).put("message", "Unsupported method");
        }
        send(reply);
    }

    private static ObjectNode envelope() { return MAPPER.createObjectNode().put("jsonrpc", "2.0"); }

    private void send(ObjectNode message) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(message);
        if (body.length > MAX_FRAME) throw new IOException("LSP request too large");
        output.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(US_ASCII));
        output.write(body);
        output.flush();
    }

    static JsonNode read(InputStream stream) throws IOException {
        var header = new ByteArrayOutputStream();
        int tail = 0;
        while (tail != 0x0d0a0d0a) {
            int b = stream.read();
            if (b == -1) throw new EOFException("LSP server disconnected");
            if (header.size() >= 8192) throw new IOException("LSP header too long");
            header.write(b);
            tail = (tail << 8) | b;
        }
        int length = -1;
        for (String line : header.toString(US_ASCII).split("\r\n")) {
            String[] parts = line.split(":", 2);
            if (parts.length != 2) throw new IOException("Invalid LSP header");
            if (!parts[0].equalsIgnoreCase("Content-Length")) continue;
            if (length != -1 || !parts[1].trim().matches("[0-9]{1,8}")) throw new IOException("Invalid LSP length");
            length = Integer.parseInt(parts[1].trim());
        }
        if (length <= 0 || length > MAX_FRAME) throw new IOException("Missing or excessive LSP length");
        byte[] body = stream.readNBytes(length);
        if (body.length != length) throw new EOFException("Incomplete LSP response");
        JsonNode frame = MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        if (frame == null || !"2.0".equals(frame.path("jsonrpc").asText())) throw new IOException("Invalid LSP frame");
        return frame;
    }
}
