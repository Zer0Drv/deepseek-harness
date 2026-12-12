package io.github.zer0drv.dsh.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.function.Consumer;

@FunctionalInterface
public interface Model {
    /** Consume Messages-format history and return the assistant's complete content blocks. */
    ArrayNode complete(String system, ArrayNode messages, ArrayNode tools, Consumer<String> text) throws Exception;

    /** A positive limit caps one model request. Zero retains the provider's normal default. */
    default ArrayNode complete(String system, ArrayNode messages, ArrayNode tools, Consumer<String> text,
                               int maxTokens) throws Exception {
        if (maxTokens < 0) throw new IllegalArgumentException("maxTokens must be nonnegative");
        if (maxTokens > 0) throw new UnsupportedOperationException("Unsupported output cap");
        return complete(system, messages, tools, text);
    }
}
