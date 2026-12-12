package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Deterministic stdio peer. An unexpected lifecycle transition fails the process. */
public final class MockLanguageServer {
    private MockLanguageServer() {}

    public static void main(String[] args) throws Exception {
        if (System.getenv("GH_TOKEN") != null || System.getenv("DEEPSEEK_API_KEY") != null) {
            throw new IllegalStateException("Inherited private environment");
        }
        String document = null;
        while (true) {
            var msg = LspConnection.read(System.in);
            String method = msg.path("method").asText();
            JsonNode params = msg.path("params");
            switch (method) {
                case "initialize" -> {
                    if (args.length > 0 && "stall".equals(args[0])) {
                        Thread.sleep(60_000);
                        return;
                    }
                    check(params.at("/capabilities/general/positionEncodings/0").asText().equals("utf-16"));
                    check(params.path("rootUri").textValue().equals(Path.of("").toRealPath().toUri().toASCIIString()));
                    var result = MAPPER.createObjectNode();
                    var capabilities = result.putObject("capabilities");
                    capabilities.put("definitionProvider", true).put("referencesProvider", true)
                            .put("implementationProvider", true).put("hoverProvider", true)
                            .put("documentSymbolProvider", true).put("textDocumentSync", 2);
                    if (args.length > 0) capabilities.put("positionEncoding", args[0]);
                    reply(msg, result);
                }
                case "initialized" -> check(document == null);
                case "textDocument/didOpen" -> {
                    check(document == null);
                    document = params.at("/textDocument/uri").textValue();
                    check(params.at("/textDocument/languageId").asText().equals("java"));
                    check(params.at("/textDocument/text").asText().equals(Files.readString(Path.of("A.java"))));
                }
                case "textDocument/didClose" -> {
                    check(document.equals(params.at("/textDocument/uri").textValue()));
                    document = null;
                }
                case "shutdown" -> {
                    check(document == null);
                    reply(msg, MAPPER.nullNode());
                }
                case "exit" -> {
                    Files.writeString(Path.of("stopped"), "yes");
                    return;
                }
                default -> {
                    check(document.equals(params.at("/textDocument/uri").textValue()));
                    if (!method.equals("textDocument/documentSymbol")) {
                        check(params.at("/position/line").asInt(-1) == 1);
                        check(params.at("/position/character").asInt(-1) == 3);
                    }
                    handle(msg, method, document);
                }
            }
        }
    }

    private static void handle(JsonNode msg, String method, String uri) throws Exception {
        var range = MAPPER.createObjectNode();
        range.putObject("start").put("line", 1).put("character", 3);
        range.putObject("end").put("line", 1).put("character", 4);
        var location = MAPPER.createObjectNode().put("uri", uri);
        location.set("range", range);
        switch (method) {
            case "textDocument/definition" -> reply(msg, location);
            case "textDocument/implementation" -> {
                var link = MAPPER.createObjectNode().put("targetUri", uri);
                link.set("targetSelectionRange", range);
                reply(msg, MAPPER.createArrayNode().add(link));
            }
            case "textDocument/references" -> {
                check(msg.at("/params/context/includeDeclaration").asBoolean());
                var outside = Path.of("..", "Outside.java").toAbsolutePath().normalize();
                reply(msg, MAPPER.createArrayNode().add(location)
                        .add(location.deepCopy().put("uri", outside.toUri().toASCIIString()))
                        .add(location.deepCopy().put("uri", "untitled:invalid")));
            }
            case "textDocument/documentSymbol" -> {
                var symbol = MAPPER.createObjectNode().put("name", "A");
                symbol.set("selectionRange", range);
                reply(msg, MAPPER.createArrayNode().add(symbol));
            }
            case "textDocument/hover" -> {
                send(MAPPER.createObjectNode().put("method", "window/logMessage"));
                send(MAPPER.createObjectNode().put("id", "edit").put("method", "workspace/applyEdit"));
                var denied = LspConnection.read(System.in);
                check("edit".equals(denied.path("id").asText()) && !denied.at("/result/applied").asBoolean(true));
                var result = MAPPER.createObjectNode();
                result.putObject("contents").put("kind", "plaintext").put("value", "变量 A");
                reply(msg, result);
            }
            default -> throw new AssertionError();
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void reply(JsonNode request, JsonNode value) throws IOException {
        send(MAPPER.createObjectNode().put("id", request.get("id").asInt()).set("result", value));
    }

    private static void send(ObjectNode msg) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(msg.put("jsonrpc", "2.0"));
        System.out.print("Content-Length: " + body.length + "\r\nContent-Type: application/vscode-jsonrpc\r\n\r\n");
        System.out.write(body);
        System.out.flush();
    }
}
