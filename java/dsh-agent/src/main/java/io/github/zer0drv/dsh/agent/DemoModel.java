package io.github.zer0drv.dsh.agent;

import com.fasterxml.jackson.databind.node.ArrayNode;
import io.github.zer0drv.dsh.core.Model;

import java.util.function.Consumer;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Explicit offline mode. Only /list invokes a tool. No fallback from real model errors. */
public final class DemoModel implements Model {
    @Override
    public ArrayNode complete(String system, ArrayNode messages, ArrayNode tools, Consumer<String> text) {
        var last = messages.get(messages.size()-1).path("content").path(0);
        var blocks = MAPPER.createArrayNode();
        if ("/list".equals(last.path("text").asText())) {
            blocks.addObject().put("type","tool_use").put("id","demo-list").put("name","list").putObject("input");
            return blocks;
        }
        String answer = "[Demo] " + ("tool_result".equals(last.path("type").asText())
                ? last.path("content").asText() : last.path("text").asText());
        text.accept(answer);
        blocks.addObject().put("type","text").put("text",answer);
        return blocks;
    }
}
