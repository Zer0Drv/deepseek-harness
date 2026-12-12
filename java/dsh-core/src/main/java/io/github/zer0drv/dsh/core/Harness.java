package io.github.zer0drv.dsh.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** Shared runtime for CLI, Web and programmatic clients. */
public interface Harness {
    String create(Path cwd) throws Exception;
    default String create(String requestedId, Path cwd) throws Exception { return create(cwd); }
    ArrayNode list(Path cwd) throws Exception;
    ArrayNode history(String id, Path cwd) throws Exception;

    /** Recorded turn count. Journal-backed runtimes also count aborted and failed attempts. */
    default int turnCount(String id, Path cwd) throws Exception {
        int count = 0;
        for (var message : history(id, cwd)) {
            if ("user".equals(message.path("role").asText())
                    && !"tool_result".equals(message.at("/content/0/type").asText())) count++;
        }
        return count;
    }

    /** Page committed events strictly after the given sequence number. */
    default ObjectNode events(String id, Path cwd, long after, int limit) throws Exception {
        throw new UnsupportedOperationException("Event history unavailable");
    }
    default ArrayNode archived(Path cwd) throws Exception { return Json.MAPPER.createArrayNode(); }
    default void archive(String id, Path cwd) throws Exception {
        throw new UnsupportedOperationException("Archive unavailable");
    }
    default void restore(String id, Path cwd) throws Exception {
        throw new UnsupportedOperationException("Restore unavailable");
    }

    /** Execute one turn. Interrupt the running thread to cancel. */
    String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events) throws Exception;

    /** A one-operation decision within the permissions of the launcher. */
    @FunctionalInterface
    interface Approval {
        boolean allow(String toolName, String callId, String reason) throws Exception;
    }

    /** Structured user questions for this turn. Absence disables the question tool. */
    @FunctionalInterface
    interface Questions {
        ObjectNode ask(ArrayNode questions) throws Exception;
    }

    record TurnOptions(String model, String effort, Integer maxTokens, Approval approval, Questions questions) {}

    default String model() { return "deepseek-flash"; }
    default String effort() { return "high"; }
    default List<String> models() { return List.of(model()); }

    /** Implementations supporting interactive clients override this overload. */
    default String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events, TurnOptions options)
            throws Exception {
        return run(id, cwd, prompt, events);
    }
}
