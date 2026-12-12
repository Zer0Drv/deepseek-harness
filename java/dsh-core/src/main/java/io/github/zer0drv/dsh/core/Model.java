package io.github.zer0drv.dsh.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.function.Consumer;

@FunctionalInterface
public interface Model {
    /** Consume Messages-format history and return the assistant's complete content blocks. */
    ArrayNode complete(String system, ArrayNode messages, ArrayNode tools, Consumer<String> text) throws Exception;
}
