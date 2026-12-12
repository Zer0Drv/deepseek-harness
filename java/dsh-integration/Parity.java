import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.agent.Agent;
import io.github.zer0drv.dsh.core.Model;
import io.github.zer0drv.dsh.session.Sessions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
        Model replay = (system, messages, tools, emit) -> {
            int index = step.getAndIncrement() * 2 + 1;
            check(index == messages.size() && index < recorded.size(), name + " unexpected model step");
            check(messages.get(0).equals(recorded.get(0)), name + " user input changed");
            if (index == 3) {
                check(messages.get(1).equals(recorded.get(1)), name + " assistant message changed");
                compareResults(messages.get(2), recorded.get(2), files.size());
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
        System.out.println("Agent replay passed: " + name);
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
