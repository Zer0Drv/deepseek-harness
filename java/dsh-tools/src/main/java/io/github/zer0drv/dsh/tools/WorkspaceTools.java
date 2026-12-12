package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.security.Workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Create one registry per session. Only expose capabilities that the host enabled. */
public final class WorkspaceTools {
    private final Workspace workspace;
    private final TextFiles files;
    private final Search search;

    public WorkspaceTools(Path cwd, String permissionMode, Predicate<String> approve) {
        workspace = new Workspace(cwd, permissionMode, approve);
        files = new TextFiles(workspace);
        search = new Search(workspace);
    }

    public List<Tool> tools() {
        var tools = new ArrayList<Tool>();
        tools.add(tool("list", "List one directory in the workspace. Defaults to the workspace root.",
                args -> search.list(path(args, "path")), "path?"));
        tools.add(tool("read", "Read numbered UTF-8 lines (2 MiB max). Offset starts at 1. Read before modifying.",
                args -> files.read(workspace.resolve(args.get("file_path").textValue(), false),
                        positive(args, "offset", 1, Integer.MAX_VALUE), positive(args, "limit", 2000, 2000)),
                "file_path", "offset?:integer", "limit?:integer"));
        tools.add(tool("glob", "Find workspace files. Patterns accept *, **, ?, {a,b}. No slash matches any basename.",
                args -> search.find(path(args, "path"), args.get("pattern").textValue(), null), "pattern", "path?"));
        tools.add(tool("grep", "Match an RE2 regular expression in UTF-8 files. Optional include is a glob.",
                args -> search.find(path(args, "path"), args.path("include").asText("*"),
                        args.get("pattern").textValue()), "pattern", "include?", "path?"));
        if (workspace.writable()) {
            tools.add(tool("write", "Create or replace a UTF-8 file. Read existing files before writing.",
                    args -> files.write(target(args), args.get("content").textValue(), false), "file_path", "content"));
            tools.add(tool("edit", "Replace a unique literal or all occurrences after reading the file.",
                    args -> files.edit(target(args), args.get("old_string").textValue(),
                            args.get("new_string").textValue(), args.path("replace_all").asBoolean(false)),
                    "file_path", "old_string", "new_string", "replace_all?:boolean"));
            tools.add(tool("apply_patch", """
                    Apply *** Begin Patch / *** End Patch with *** Add File:, *** Delete File:, or *** Update File:.
                    Start update hunks with @@ and prefix context, removals, and additions with space, -, +.
                    Read existing files first. Use *** Move to: after Update File to rename.
                    """, args -> new Patch(workspace, files).apply(args.get("input").textValue()), "input"));
        }
        if (workspace.shellEnabled() && Files.isExecutable(Path.of("/bin/bash"))) {
            tools.add(tool("bash", "Execute an unsandboxed command after one-time approval. Timeout up to 120000 ms.",
                    args -> Shell.run(workspace, path(args, "workdir"), args.get("command").textValue(),
                            positive(args, "timeoutMs", 30_000, 120_000)),
                    "description", "command", "workdir?", "timeoutMs?:integer"));
        }
        return List.copyOf(tools);
    }

    private Path target(ObjectNode args) throws Exception {
        return workspace.resolve(args.get("file_path").textValue(), true);
    }

    private Path path(ObjectNode args, String key) throws Exception {
        return workspace.resolve(args.path(key).asText("."), false);
    }

    private static int positive(ObjectNode args, String key, int fallback, int max) {
        int n = args.path(key).asInt(fallback);
        if (n < 1 || n > max) throw new IllegalArgumentException(key + " must be between 1 and " + max);
        return n;
    }

    @FunctionalInterface
    private interface Action {
        String run(ObjectNode args) throws Exception;
    }

    /** Field notation: name[?][:type], required string by default. */
    private static Tool tool(String name, String description, Action action, String... fields) {
        var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (String field : fields) {
            var parts = field.split(":");
            String key = parts[0].replace("?", "");
            if (!parts[0].endsWith("?")) required.add(key);
            properties.putObject(key).put("type", parts.length == 1 ? "string" : parts[1]);
        }
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return description; }
            @Override public ObjectNode schema() { return schema.deepCopy(); }
            @Override public String execute(ObjectNode args) throws Exception {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                for (var key : required) {
                    if (!args.hasNonNull(key.textValue())) throw new IllegalArgumentException("Missing " + key.textValue());
                }
                for (var entry : args.properties()) {
                    var value = entry.getValue();
                    boolean valid = switch (properties.path(entry.getKey()).path("type").asText()) {
                        case "string" -> value.isTextual();
                        case "integer" -> value.isIntegralNumber() && value.canConvertToInt();
                        case "boolean" -> value.isBoolean();
                        default -> false;
                    };
                    if (!valid) throw new IllegalArgumentException("Invalid parameter: " + entry.getKey());
                }
                return action.run(args);
            }
        };
    }
}
