import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.agent.Agent;
import io.github.zer0drv.dsh.acp.AcpServer;
import io.github.zer0drv.dsh.sdk.JsonRpcEndpoint;
import io.github.zer0drv.dsh.sdk.SdkServer;
import io.github.zer0drv.dsh.core.Model;
import io.github.zer0drv.dsh.session.Sessions;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Run from the Java repository root with the shaded CLI JAR on the classpath. */
public final class Parity {
    public static void main(String[] args) throws Exception {
        check(args.length == 1, "Expected the path of the upstream checkout");
        var upstream = Path.of(args[0]).toRealPath();
        var fixtures = upstream.resolve("snapshots/session");
        var scratch = Files.createTempDirectory("dsh-parity-");
        try {
            var sessions = new Sessions(scratch.resolve("store"));
            var exports = Files.createDirectory(scratch.resolve("exports"));
            try (var children = Files.list(fixtures)) {
                var logs = children.map(path -> path.resolve("session.v4.jsonl"))
                        .filter(Files::isRegularFile).sorted().toList();
                check(logs.size() == 161, "Expected 161 main V4 logs at the documented upstream revision");
                for (var file : logs) {
                    String id = sessions.importLog(file, scratch);
                    String name = file.getParent().getFileName().toString();
                    check(sessions.replay(id, scratch).equals(sessions.history(id, scratch)), name + " replay changed");
                    checkJournal(file, sessions, id, scratch);
                    sessions.exportLog(id, scratch, exports.resolve(name + ".jsonl.zstd"));
                }
            }
            var verifier = Path.of("dsh-integration/verify.mjs").toRealPath();
            var process = new ProcessBuilder("node", "--import", "tsx/esm", "--input-type=module", "-", exports.toString())
                    .directory(upstream.toFile()).inheritIO().redirectInput(verifier.toFile()).start();
            check(process.waitFor() == 0, "Upstream V4 comparison failed");

            replay(fixtures, scratch, sessions, "text-turn", "PONG", List.of());
            replay(fixtures, scratch, sessions, "fs-read", "DONE", List.of("greeting.txt"));
            replay(fixtures, scratch, sessions, "fs-read-window", "DONE", List.of("big.txt"));
            replay(fixtures, scratch, sessions, "parallel-tool-calls", "DONE", List.of("a.txt", "b.txt"));
        } finally {
            try (var files = Files.walk(scratch)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static void checkJournal(Path file, Sessions sessions, String id, Path scratch) throws Exception {
        var lines = Files.readAllLines(file);
        long cursor = -1;
        int index = 1;
        while (true) {
            var page = sessions.events(id, scratch, cursor, 32);
            for (var event : page.get("events")) {
                check(event.path("seq").asLong(-1) == ++cursor, "Journal skipped an event");
                var row = MAPPER.readTree(lines.get(index++));
                row.properties().forEach(e -> check(e.getValue().equals(event.path(e.getKey())),
                        "Journal modified an imported field " + e.getKey()));
            }
            check(page.get("next").asLong() == cursor, "Journal cursor mismatch");
            if (!page.get("hasMore").asBoolean()) break;
            check(!page.get("events").isEmpty(), "Non-advancing journal page");
        }
        check(index == lines.size(), "Incomplete journal");
    }

    /** Only the model is a fixture. File reads use the actual Java tools in a private workspace. */
    private static void replay(Path fixtures, Path scratch, Sessions sessions, String name,
                               String expectedAnswer, List<String> files) throws Exception {
        var source = fixtures.resolve(name);
        var workspace = Files.createDirectory(scratch.resolve(name));
        for (String file : files) Files.copy(source.resolve("workspace").resolve(file), workspace.resolve(file));

        var log = source.resolve(files.isEmpty() ? "writer.expected.jsonl" : "session.v4.jsonl");
        var recorded = sessions.history(sessions.importLog(log, workspace), workspace);
        check(recorded.size() == (files.isEmpty() ? 2 : 4), name + " unexpected fixture shape");
        var step = new AtomicInteger();
        var prefix = MAPPER.createArrayNode();
        Model replay = (system, messages, tools, emit) -> {
            int index = step.getAndIncrement() * 2 + 1;
            int base = prefix.size();
            check(index + base == messages.size() && index < recorded.size(), name + " unexpected model step");
            for (int i=0; i<base; i++) check(prefix.get(i).equals(messages.get(i)), name + " history changed");
            check(messages.get(base).equals(recorded.get(0)), name + " user input changed");
            if (index == 3) {
                check(messages.get(base + 1).equals(recorded.get(1)), name + " assistant message changed");
                compareResults(messages.get(base + 2), recorded.get(2), files.size());
            }
            var response = (ArrayNode) recorded.get(index).get("content");
            for (var block : response) {
                if ("tool_use".equals(block.path("type").asText())) {
                    check("read".equals(block.path("name").asText())
                            && files.contains(block.at("/input/file_path").asText()), name + " unexpected tool");
                }
                if ("text".equals(block.path("type").asText())) emit.accept(block.get("text").textValue());
            }
            return response.deepCopy();
        };
        var agent = new Agent(sessions, replay);
        var events = new ArrayList<ObjectNode>();
        String id = agent.create(workspace);
        String answer = agent.run(id, workspace, recorded.at("/0/content/0/text").textValue(), events::add);
        check(expectedAnswer.equals(answer), name + " final answer changed");
        check(step.get() == (files.isEmpty() ? 1 : 2), name + " model call count changed");
        for (var type : List.of("tool_call", "tool_result")) {
            check(events.stream().filter(e -> type.equals(e.path("type").asText())).count() == files.size(),
                    name + " " + type + " count changed");
        }
        check("completed".equals(events.getLast().at("/reason/kind").asText()), name + " did not complete");
        var saved = new Sessions(scratch.resolve("store")).history(id, workspace);
        check(saved.size() == recorded.size() && saved.get(saved.size() - 1).equals(recorded.get(recorded.size() - 1)),
                name + " persisted history changed");
        check(saved.equals(sessions.replay(id, workspace)), "Journal lost native wire details");
        for (boolean sdk : List.of(true, false)) {
            step.set(0);
            prefix.addAll(saved);
            JsonRpcEndpoint endpoint = sdk ? new SdkServer(agent, workspace) : new AcpServer(agent, workspace);
            try (var connection = new Rpc(endpoint)) {
                connection.request("initialize", MAPPER.createObjectNode().put("protocolVersion", 1));
                var session = MAPPER.createObjectNode().put("sessionId", id).put("cwd", workspace.toString());
                connection.request("session/resume", session);
                var params = session.deepCopy();
                params.set(sdk ? "contentBlocks" : "prompt", recorded.at("/0/content"));
                var result = connection.request("session/prompt", params);
                if (sdk) connection.request("session/wait", session);
                else check("end_turn".equals(result.path("stopReason").asText()), "ACP turn failed");
                connection.request("shutdown", MAPPER.createObjectNode());
            }
            check(step.get() == (files.isEmpty() ? 1 : 2), "Wrong number of RPC steps");
            check(sessions.replay(id, workspace).equals(prefix.deepCopy().addAll(saved)), "Unexpected RPC history");
        }
        System.out.println("Agent + SDK resume + ACP resume passed: " + name);
    }

    /** Exercise real protocol framing without creating a network endpoint or launching shell commands. */
    private static final class Rpc implements AutoCloseable {
        private final PipedOutputStream input = new PipedOutputStream();
        private final LinkedBlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
        private final FutureTask<Void> server;
        private int id;

        Rpc(JsonRpcEndpoint endpoint) throws IOException {
            var receiver = new PipedInputStream(input);
            var output = new ByteArrayOutputStream() {
                @Override public synchronized void flush() {
                    if (size() > 0) {
                        frames.add(toByteArray());
                        reset();
                    }
                }
            };
            server = new FutureTask<>(() -> {
                try (receiver) {
                    endpoint.serve(receiver, output);
                }
                return null;
            });
            Thread.startVirtualThread(server);
        }

        JsonNode request(String method, ObjectNode params) throws Exception {
            var msg = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", ++id).put("method", method);
            msg.set("params", params);
            input.write(MAPPER.writeValueAsBytes(msg));
            input.write('\n');
            input.flush();
            while (true) {
                byte[] raw = frames.poll(15, TimeUnit.SECONDS);
                check(raw != null, method + " timeout");
                JsonNode frame = MAPPER.readTree(raw);
                if (!frame.has("id")) continue;
                check(frame.path("id").asInt() == id && frame.has("result"), method + " error " + frame.path("error"));
                return frame.get("result");
            }
        }

        @Override public void close() throws Exception {
            input.close();
            server.get(10, TimeUnit.SECONDS);
        }
    }

    private static void compareResults(JsonNode actual, JsonNode recorded, int count) {
        var results = actual.path("content");
        var expected = recorded.path("content");
        check(results.size() == count && expected.size() == count, "Wrong number of read results");
        for (int i = 0; i < count; i++) {
            var item = results.get(i);
            check(!item.path("is_error").asBoolean(true), "Read failed");
            check(item.path("tool_use_id").equals(expected.get(i).get("tool_use_id")), "Read ID changed");
            // Compare all numbered lines, ignoring the two runtimes' different rendering wrappers.
            var sourceLines = expected.get(i).at("/content/0/text").asText().lines()
                    .filter(line -> line.matches("[0-9]+: .*")).map(line -> line.replaceFirst(": ", "\t")).toList();
            var readLines = item.path("content").asText().lines().filter(line -> line.matches("[0-9]+\t.*")).toList();
            check(!sourceLines.isEmpty() && readLines.equals(sourceLines), "Read returned different lines");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
