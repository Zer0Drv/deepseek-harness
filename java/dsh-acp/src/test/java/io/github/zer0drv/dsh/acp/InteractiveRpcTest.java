package io.github.zer0drv.dsh.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import io.github.zer0drv.dsh.sdk.HarnessSdk;
import io.github.zer0drv.dsh.sdk.JsonRpcEndpoint;
import io.github.zer0drv.dsh.sdk.SdkServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

/** Real duplex streams. Replies depend on unpredictable request ids from the server. */
class InteractiveRpcTest {
    @TempDir Path cwd;

    private static final class InteractiveRuntime implements Harness {
        public String create(Path cwd) { return "s1"; }
        public String create(String id, Path cwd) { return id; }
        public ArrayNode list(Path cwd) { return MAPPER.createArrayNode(); }
        public ArrayNode history(String id, Path cwd) { return MAPPER.createArrayNode(); }
        public List<String> models() { return List.of(model(), "alternate"); }

        public String run(String id, Path cwd, String text, Consumer<ObjectNode> events) {
            throw new AssertionError("Expected the configured turn overload");
        }

        public String run(String id, Path cwd, String text, Consumer<ObjectNode> events, TurnOptions options)
                throws Exception {
            String answer = switch (text) {
                case "write" -> {
                    if (options.approval() == null) yield "disabled";
                    yield options.approval().allow("write", "call1", "Change test file") ? "allowed" : "denied";
                }
                case "ask" -> {
                    if (options.questions() == null) yield "disabled";
                    var questions = MAPPER.createArrayNode();
                    questions.addObject().put("id", "q1").put("question", "Name?");
                    yield options.questions().ask(questions).at("/answers/0/custom").asText("cancelled");
                }
                case "limit" -> String.valueOf(options.maxTokens());
                default -> options.model() + "/" + options.effort();
            };
            events.accept(MAPPER.createObjectNode().put("type", "text").put("text", answer));
            return answer;
        }
    }

    /** An open client connection exercising the input loop while virtual threads wait for responses. */
    private static final class Client implements AutoCloseable {
        private final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();
        private final PipedOutputStream upstream = new PipedOutputStream();
        private final FutureTask<Void> serving;
        private int nextId;

        Client(JsonRpcEndpoint endpoint) throws Exception {
            var input = new PipedInputStream(upstream, 8192);
            var output = new ByteArrayOutputStream() {
                @Override public void flush() throws IOException {
                    frames.add(MAPPER.readTree(toByteArray()));
                    reset();
                }
            };
            serving = new FutureTask<>(() -> {
                endpoint.serve(input, output);
                return null;
            });
            Thread.startVirtualThread(serving);
        }

        int start(String method, String params) throws Exception {
            int id = ++nextId;
            send(MAPPER.createObjectNode().put("method", method).put("id", id)
                    .set("params", MAPPER.readTree(params)));
            return id;
        }

        JsonNode call(String method, String params) throws Exception {
            int id = start(method, params);
            JsonNode frame = until(msg -> msg.path("id").asInt() == id);
            assertFalse(frame.has("error"), frame.toString());
            return frame.get("result");
        }

        void send(ObjectNode frame) throws IOException {
            var line = frame.put("jsonrpc", "2.0") + "\n";
            upstream.write(line.getBytes(StandardCharsets.UTF_8));
            upstream.flush();
        }

        void respond(JsonNode request, String result) throws Exception {
            var frame = MAPPER.createObjectNode();
            frame.set("id", request.get("id"));
            send(frame.set("result", MAPPER.readTree(result)));
        }

        JsonNode method(String name) throws Exception {
            return until(frame -> name.equals(frame.path("method").asText()));
        }

        JsonNode until(Predicate<JsonNode> match) throws Exception {
            while (true) {
                var frame = frames.poll(3, TimeUnit.SECONDS);
                assertNotNull(frame, "Timed out reading frame");
                if (match.test(frame)) return frame;
            }
        }

        void sdkPrompt(String sessionId, String text) throws Exception {
            var receipt = call("session/query", """
                    {"sessionId":"%s","contentBlocks":[{"type":"text","text":"%s"}]}
                    """.formatted(sessionId, text));
            assertEquals("prompt", receipt.path("kind").asText());
        }

        String answer() throws Exception {
            return until(msg -> "assistant/message".equals(msg.at("/params/event/type").textValue()))
                    .at("/params/event/data/message/content/0/text").asText();
        }

        @Override public void close() throws Exception {
            upstream.close();
            serving.get(4, TimeUnit.SECONDS);
        }
    }

    @Test void embeddedSdkOffersPerTurnCallbacksAndSettings() throws Exception {
        try (var sdk = new HarnessSdk(new InteractiveRuntime(), cwd)) {
            var session = sdk.create();
            var options = new Harness.TurnOptions("alternate", "high", null,
                    (name, id, reason) -> "write".equals(name) && "call1".equals(id), null);
            assertEquals("alternate/high", session.run("config", event -> {}, options));
            assertEquals("allowed", session.runAsync("write", event -> {}, options).get(3, TimeUnit.SECONDS));
        }
    }

    @Test void sdkRejectsInvalidHandshakeBeforeAcceptingValidOne() throws Exception {
        try (var client = new Client(new SdkServer(new InteractiveRuntime(), cwd))) {
            for (var params : List.of("{\"approvalRequests\":\"true\"}", "{\"maxTokens\":0}",
                    "{\"maxTokens\":-1}", "{\"maxTokens\":0.5}", "{\"maxTokens\":2147483648}",
                    "{\"model\":\"missing\"}", "{\"capabilities\":{\"userQuestions\":1}}")) {
                int id = client.start("initialize", params);
                assertEquals(-32602, client.until(msg -> msg.path("id").asInt() == id).at("/error/code").asInt());
            }
            client.call("initialize", "{\"maxTokens\":321}");
            client.sdkPrompt("s1", "limit");
            assertEquals("321", client.answer());
            client.sdkPrompt("s1", "ask");
            assertEquals("disabled", client.answer());
        }
    }

    @Test void sdkOptInAndQuestionRoundTripDoNotBlockOtherSessions() throws Exception {
        try (var client = new Client(new SdkServer(new InteractiveRuntime(), cwd))) {
            client.call("initialize", """
                    {"capabilities":{"userQuestions":true},"model":"alternate","reasoningEffort":"low"}
                    """);
            client.sdkPrompt("s1", "ask");
            var request = client.method("user-question/ask");
            assertEquals("s1", request.at("/params/sessionId").asText());
            assertEquals("Name?", request.at("/params/questions/0/question").asText());
            client.sdkPrompt("s2", "config");
            assertEquals("alternate/low", client.answer());
            client.respond(request, """
                    {"answers":[{"id":"q1","selected":[],"custom":"Lin"}]}
                    """);
            assertEquals("Lin", client.answer());
            client.sdkPrompt("s1", "write");
            assertEquals("disabled", client.answer());
        }
    }

    @Test void cancellingQuestionNotifiesClientAndLateAnswerCannotAffectNextPrompt() throws Exception {
        try (var client = new Client(new SdkServer(new InteractiveRuntime(), cwd))) {
            client.call("initialize", "{\"capabilities\":{\"userQuestions\":true}}");
            client.sdkPrompt("s1", "ask");
            var request = client.method("user-question/ask");
            client.send(MAPPER.createObjectNode().put("method", "session/cancel")
                    .set("params", MAPPER.createObjectNode().put("sessionId", "s1")));
            var cancelled = client.method("user-question.cancelled");
            assertEquals(request.at("/params/requestId"), cancelled.at("/params/requestId"));
            var terminal = client.until(msg -> "turn/end".equals(msg.at("/params/event/type").textValue()));
            assertEquals("aborted", terminal.at("/params/event/data/reason/kind").asText());
            client.sdkPrompt("s1", "ask");
            var second = client.method("user-question/ask");
            client.respond(request, "{\"cancelled\":true}");
            client.respond(second, "{\"answers\":[{\"id\":\"q1\",\"selected\":[],\"custom\":\"new\"}]}");
            assertEquals("new", client.answer());
        }
    }

    @Test void sdkApprovalMustBeExplicitPerCallAndDisconnectFailsClosed() throws Exception {
        var client = new Client(new SdkServer(new InteractiveRuntime(), cwd));
        try (client) {
            client.call("initialize", "{\"approvalRequests\":true}");
            client.sdkPrompt("s1", "write");
            var request = client.method("approval/request");
            assertEquals("call1", request.at("/params/callId").textValue());
            client.respond(request, "{\"outcome\":\"allowed-once\"}");
            assertEquals("allowed", client.answer());
            client.sdkPrompt("s1", "write");
            client.respond(client.method("approval/request"), "{\"outcome\":\"allow-always\"}");
            assertEquals("denied", client.answer());
            client.sdkPrompt("s1", "write");
            client.method("approval/request");
        }
        assertEquals("denied", client.answer());
    }

    @Test void acpRequestCancellationInterruptsApprovalAndDiscardsLateGrant() throws Exception {
        try (var client = new Client(new AcpServer(new InteractiveRuntime(), cwd))) {
            client.call("initialize", "{\"protocolVersion\":1}");
            client.call("session/new", "{}");
            var prompt = "{\"sessionId\":\"s1\",\"prompt\":[{\"type\":\"text\",\"text\":\"write\"}]}";
            int id = client.start("session/prompt", prompt);
            var first = client.method("session/request_permission");
            client.send(MAPPER.createObjectNode().put("method", "$/cancel_request")
                    .set("params", MAPPER.createObjectNode().put("id", id)));
            assertEquals("cancelled", client.until(frame -> frame.path("id").asInt() == id)
                    .at("/result/stopReason").asText());
            client.start("session/prompt", prompt);
            var second = client.method("session/request_permission");
            client.respond(first, "{\"outcome\":{\"outcome\":\"selected\",\"optionId\":\"allow-once\"}}");
            client.respond(second, "{\"outcome\":{\"outcome\":\"cancelled\"}}");
            assertEquals("denied", client.method("session/update").at("/params/update/content/text").textValue());
        }
    }

    @Test void acpConfigAndPermissionAreBoundToSessionAndCall() throws Exception {
        try (var client = new Client(new AcpServer(new InteractiveRuntime(), cwd))) {
            client.call("initialize", "{\"protocolVersion\":1}");
            var config = client.call("session/new", "{}");
            var offered = config.at("/configOptions/0/options/1/value");
            assertTrue(offered.isTextual());
            client.call("session/set_config_option",
                    "{\"sessionId\":\"s1\",\"configId\":\"model\",\"value\":" + offered + "}");
            var changed = client.call("session/set_config_option", """
                    {"sessionId":"s1","configId":"reasoning_effort","value":"max"}
                    """);
            assertEquals("max", changed.at("/configOptions/1/currentValue").asText());
            int id = client.start("session/prompt", """
                    {"sessionId":"s1","prompt":[{"type":"text","text":"config"}]}
                    """);
            assertEquals("alternate/max", client.method("session/update").at("/params/update/content/text").asText());
            client.until(frame -> frame.path("id").asInt() == id);
            client.start("session/prompt", """
                    {"sessionId":"s1","prompt":[{"type":"text","text":"write"}]}
                    """);
            var request = client.method("session/request_permission");
            assertEquals("call1", request.at("/params/toolCall/toolCallId").textValue());
            assertEquals("allow_once", request.at("/params/options/0/kind").textValue());
            client.respond(request, "{\"outcome\":{\"outcome\":\"selected\",\"optionId\":\"allow-once\"}}");
            assertEquals("allowed", client.method("session/update").at("/params/update/content/text").textValue());
        }
    }
}
