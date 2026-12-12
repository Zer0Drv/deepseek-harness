package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

class LspToolTest {
    @TempDir Path root;

    private static List<String> mock(String... args) {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                MockLanguageServer.class.getName()));
        command.addAll(List.of(args));
        return command;
    }

    private static ObjectNode input(String operation) {
        return MAPPER.createObjectNode().put("operation", operation)
                .put("file_path", "A.java").put("line", 2).put("character", 4);
    }

    @Test void stdioLifecycleAndOperations() throws Exception {
        Path source = Files.writeString(root.resolve("A.java"), "class A {\n   int n;\n}\n");
        var tool = new LspTool(mock(), root);
        try (tool) {
            assertEquals("A.java:2:4", tool.execute(input("goToDefinition")));
            Files.writeString(source, "class A {\n   int m;\n}\n");
            assertEquals("A.java:2:4", tool.execute(input("goToImplementation")));
            assertEquals("A.java:2:4", tool.execute(input("findReferences")));
            assertEquals("变量 A", tool.execute(input("hover")));
            var symbols = input("documentSymbol");
            symbols.remove(List.of("line", "character"));
            assertEquals("A.java:2:4 A", tool.execute(symbols));
        }
        assertEquals("yes", Files.readString(root.resolve("stopped")));
        assertThrows(IllegalStateException.class, () -> tool.execute(input("hover")));
    }

    @Test void invalidRequestsNeverStartServer() throws Exception {
        Files.writeString(root.resolve("A.java"), "class A {}");
        try (var tool = new LspTool(List.of("invalid-mock-bin"), root)) {
            assertThrows(SecurityException.class, () -> tool.execute(input("hover").put("file_path", "../A.java")));
            assertThrows(SecurityException.class, () -> tool.execute(input("hover").put("file_path", ".env")));
            assertThrows(IllegalArgumentException.class, () -> tool.execute(input("hover").put("line", 0)));
            assertThrows(IllegalArgumentException.class, () -> tool.execute(input("hover").put("character", 3.5)));
            assertThrows(IllegalArgumentException.class, () -> tool.execute(input("rename")));
        }
    }

    @Test void rejectsUnsupportedEncoding() throws IOException {
        Files.writeString(root.resolve("A.java"), "class A {}");
        try (var tool = new LspTool(mock("utf-8"), root)) {
            IOException failure = assertThrows(IOException.class, () -> tool.execute(input("hover")));
            assertTrue(failure.getMessage().contains("UTF-16"));
        }
    }

    @Test void shutsDownStalledServer() throws IOException {
        Files.writeString(root.resolve("A.java"), "class A {}");
        try (var tool = new LspTool(mock("stall"), root, Duration.ofMillis(500))) {
            assertThrows(TimeoutException.class, () -> tool.execute(input("hover")));
        }
    }

    @Test void rejectsBadStdioFrames() {
        for (String data : List.of(
                "Content-Length: 10000000\r\n\r\n",
                "Content-Length: 4\r\n\r\n{}",
                "Content-Length: 1\r\nContent-Length: 2\r\n\r\n{}",
                "Content-Type: text/plain\r\n\r\n{}",
                "x".repeat(9000))) {
            assertThrows(IOException.class, () -> LspConnection.read(new ByteArrayInputStream(data.getBytes(US_ASCII))));
        }
    }

    private static List<String> diagnosticCommand(String mode) {
        var command = mock(mode);
        command.set(command.indexOf(MockLanguageServer.class.getName()), DiagnosticServer.class.getName());
        return command;
    }

    @Test void readPullAndPushDiagnostics() throws Exception {
        Files.writeString(root.resolve("A.java"), "class A {}");
        var query = MAPPER.createObjectNode().put("operation", "diagnostics").put("file_path", "A.java");
        for (String mode : List.of("pull", "push")) {
            try (var tool = new LspTool(diagnosticCommand(mode), root)) {
                assertEquals("A.java:2:4 warning unused variable", tool.execute(query));
                assertEquals("A.java:2:4 warning unused variable", tool.execute(query));
            }
        }
    }

    @Test void rejectMalformedDiagnosticReport() throws Exception {
        Files.writeString(root.resolve("A.java"), "class A {}");
        try (var tool = new LspTool(diagnosticCommand("invalid"), root)) {
            var error = assertThrows(IOException.class, () -> tool.execute(input("diagnostics")));
            assertTrue(error.getMessage().contains("Expected a full"));
        }
    }

    public static final class DiagnosticServer {
        public static void main(String[] args) throws Exception {
            boolean push = "push".equals(args[0]);
            while (true) {
                var request = LspConnection.read(System.in);
                String method = request.path("method").asText();
                var reply = MAPPER.createObjectNode().put("id", request.path("id").asInt());
                var result = reply.putObject("result");
                switch (method) {
                    case "initialize" -> {
                        if (!request.at("/params/capabilities/textDocument/diagnostic").isObject()) return;
                        var capabilities = result.putObject("capabilities").put("textDocumentSync", 1);
                        if (!push) capabilities.putObject("diagnosticProvider").put("identifier", "test");
                    }
                    case "initialized", "textDocument/didClose" -> { continue; }
                    case "textDocument/didOpen" -> {
                        if (!push) continue;
                        String uri = request.at("/params/textDocument/uri").asText();
                        var notice = MAPPER.createObjectNode().put("method", "textDocument/publishDiagnostics");
                        var payload = notice.putObject("params").put("uri", "file:///unrelated");
                        payload.putArray("diagnostics");
                        send(notice);
                        payload.put("uri", uri).put("version", 0);
                        send(notice);
                        payload.put("version", 1);
                        payload.putArray("diagnostics").add(diagnostic());
                        send(notice);
                        continue;
                    }
                    case "textDocument/diagnostic" -> {
                        if (push || !request.at("/params/identifier").asText().equals("test")) return;
                        result.put("kind", "invalid".equals(args[0]) ? "unchanged" : "full");
                        result.putArray("items").add(diagnostic());
                    }
                    case "shutdown" -> reply.putNull("result");
                    case "exit" -> { return; }
                    default -> throw new AssertionError(method);
                }
                send(reply);
            }
        }

        private static ObjectNode diagnostic() {
            var item = MAPPER.createObjectNode().put("severity", 2).put("message", "unused variable");
            var range = item.putObject("range");
            range.putObject("start").put("line", 1).put("character", 3);
            range.putObject("end").put("line", 1).put("character", 4);
            return item;
        }

        private static void send(ObjectNode frame) throws IOException {
            byte[] body = MAPPER.writeValueAsBytes(frame.put("jsonrpc", "2.0"));
            System.out.print("Content-Length: " + body.length + "\r\n\r\n");
            System.out.write(body);
            System.out.flush();
        }
    }
}
