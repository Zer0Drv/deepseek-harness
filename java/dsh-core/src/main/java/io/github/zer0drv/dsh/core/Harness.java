package io.github.zer0drv.dsh.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Shared runtime for CLI, Web and programmatic clients. */
public interface Harness {
    String create(Path cwd) throws Exception;
    default String create(String requestedId, Path cwd) throws Exception { return create(cwd); }
    ArrayNode list(Path cwd) throws Exception;
    ArrayNode history(String id, Path cwd) throws Exception;

    /** Execute one turn. Interrupt the running thread to cancel. */
    String run(String id, Path cwd, String prompt, Consumer<ObjectNode> events) throws Exception;
}
