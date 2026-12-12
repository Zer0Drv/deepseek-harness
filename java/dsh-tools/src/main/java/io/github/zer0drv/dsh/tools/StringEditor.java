package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.security.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Alternate editor vocabulary over the same workspace checks and read observations as read/write/edit. */
final class StringEditor implements Tool {
    private static final List<String> COMMANDS = List.of("view", "create", "str_replace", "insert");
    private final Workspace workspace;
    private final TextFiles files;
    private final Search search;

    StringEditor(Workspace workspace, TextFiles files, Search search) {
        this.workspace = workspace;
        this.files = files;
        this.search = search;
    }

    @Override public String name() { return "str_replace_editor"; }

    @Override public String description() {
        return """
                View, create or edit a workspace file. View first, optionally with inclusive view_range [start,end]
                where -1 means EOF. Create a new file with file_text. Replace a unique old_str with new_str
                (omit new_str to delete). Insert new_str after insert_line, with 0 for the beginning.
                """;
    }

    @Override public ObjectNode schema() {
        var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("command").add("path");
        var fields = schema.putObject("properties");
        var commands = fields.putObject("command").put("type", "string").putArray("enum");
        COMMANDS.forEach(commands::add);
        fields.putObject("path").put("type", "string");
        for (String key : List.of("file_text", "old_str", "new_str")) {
            fields.putObject(key).putArray("type").add("string").add("null");
        }
        fields.putObject("insert_line").putArray("type").add("integer").add("null");
        var range = fields.putObject("view_range").put("minItems", 2).put("maxItems", 2);
        range.putArray("type").add("array").add("null");
        range.putObject("items").put("type", "integer");
        return schema;
    }

    @Override public String execute(ObjectNode input) throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String command = string(input, "command");
        if (!COMMANDS.contains(command)) throw new IllegalArgumentException("Unsupported editor command");
        Path file = workspace.resolve(string(input, "path"), !command.equals("view"));
        return switch (command) {
            case "view" -> view(file, input.path("view_range"));
            case "create" -> files.write(file, string(input, "file_text"), true);
            case "str_replace" -> files.edit(file, string(input, "old_str"),
                    input.has("new_str") ? string(input, "new_str") : "", false);
            case "insert" -> files.insert(file, integer(input.path("insert_line")), string(input, "new_str"));
            default -> throw new AssertionError(command);
        };
    }

    private String view(Path path, JsonNode range) throws IOException {
        boolean entire = range.isNull() || range.isMissingNode();
        if (Files.isDirectory(path)) {
            if (!entire) throw new IllegalArgumentException("view_range requires a file");
            return search.list(path);
        }
        if (entire) return files.view(path, 1, -1);
        if (!range.isArray() || range.size() != 2) throw new IllegalArgumentException("Expected [start,end]");
        return files.view(path, integer(range.get(0)), integer(range.get(1)));
    }

    private static String string(ObjectNode input, String name) {
        if (!input.path(name).isTextual()) throw new IllegalArgumentException("Expected string " + name);
        return input.get(name).textValue();
    }

    private static int integer(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException("Expected line number");
        return value.intValue();
    }
}
