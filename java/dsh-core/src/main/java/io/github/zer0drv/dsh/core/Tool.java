package io.github.zer0drv.dsh.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** One tool available within a single agent scope. */
public interface Tool {
    String name();
    String description();
    ObjectNode schema();
    String execute(ObjectNode input) throws Exception;
}
