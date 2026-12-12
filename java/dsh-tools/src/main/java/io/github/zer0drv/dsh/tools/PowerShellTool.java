package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.security.ShellSandbox;
import io.github.zer0drv.dsh.security.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Opt-in, one-shot PowerShell 7 on a trusted host installation. No execution-policy override. */
public final class PowerShellTool implements Tool {
    private static final Set<String> FIELDS = Set.of("description", "command", "workdir", "timeoutMs");
    private final Workspace workspace;
    private final ShellSandbox sandbox;
    private final Path executable;

    public PowerShellTool(Path cwd, String permissionMode, java.util.function.Predicate<String> approve,
                          String shellSandbox) {
        this(cwd, permissionMode, approve, shellSandbox, null);
    }

    PowerShellTool(Path cwd, String permissionMode, java.util.function.Predicate<String> approve,
                   String shellSandbox, Path supplied) {
        workspace = new Workspace(cwd, permissionMode, approve);
        sandbox = new ShellSandbox(shellSandbox);
        if (!workspace.shellEnabled()) {
            throw new IllegalArgumentException("PowerShell requires danger-full-access and interactive approval");
        }
        if (!"off".equals(sandbox.backend()) && !"Linux".equals(System.getProperty("os.name"))) {
            throw new IllegalArgumentException("Native shell isolation requires Linux");
        }
        List<Path> candidates;
        if (supplied != null) candidates = List.of(supplied);
        else if (java.io.File.separatorChar == '\\') {
            candidates = List.of(Path.of("C:\\Program Files\\PowerShell\\7\\pwsh.exe"));
        } else {
            candidates = List.of(Path.of("/usr/bin/pwsh"), Path.of("/usr/local/bin/pwsh"),
                    Path.of("/opt/microsoft/powershell/7/pwsh"), Path.of("/opt/homebrew/bin/pwsh"));
        }
        var selected = candidates.stream().filter(Files::isRegularFile).filter(Files::isExecutable).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Install PowerShell 7 in a trusted system location"));
        try {
            executable = selected.toRealPath();
        } catch (IOException failure) {
            throw new IllegalArgumentException("PowerShell executable inaccessible", failure);
        }
        if (executable.startsWith(workspace.root())) throw new IllegalArgumentException("PowerShell must be outside workspace");
    }

    @Override public String name() { return "pwsh"; }

    @Override public String description() {
        return "Run one noninteractive PowerShell 7 command with explicit approval. Separate process per call. "
                + "Shell write sandbox: " + sandbox.backend() + ". Use workdir for a project subdirectory.";
    }

    @Override public ObjectNode schema() {
        var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("description").add("command");
        var props = schema.putObject("properties");
        for (String name : List.of("description", "command", "workdir")) {
            props.putObject(name).put("type", "string").put("minLength", 1);
        }
        props.putObject("timeoutMs").put("type", "integer").put("minimum", 1).put("maximum", 120_000);
        return schema;
    }

    private static String value(ObjectNode input, String name) {
        var item = input.path(name);
        if (!item.isTextual() || item.textValue().isBlank()) throw new IllegalArgumentException("Required string: " + name);
        return item.textValue();
    }

    @Override public String execute(ObjectNode input) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        for (var entry : input.properties()) {
            if (!FIELDS.contains(entry.getKey())) throw new IllegalArgumentException("Unknown PowerShell option");
        }
        value(input, "description");
        String command = value(input, "command");
        Path cwd = workspace.resolve(input.has("workdir") ? value(input, "workdir") : ".", false);
        if (!Files.isDirectory(cwd)) throw new IllegalArgumentException("Expected workdir to be a directory");
        int timeout = 30_000;
        if (input.has("timeoutMs")) {
            var n = input.get("timeoutMs");
            if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 1 || n.intValue() > 120_000) {
                throw new IllegalArgumentException("timeoutMs must be an integer in 1..120000");
            }
            timeout = n.intValue();
        }
        var request = MAPPER.createObjectNode().put("executable", executable.toString()).put("cwd", cwd.toString())
                .put("command", command).put("timeoutMs", timeout).put("writeSandbox", sandbox.backend());
        if (!sandbox.backend().equals("off")) request.put("writableWorkspace", workspace.root().toString());
        if (command.indexOf(0) >= 0 || request.toString().codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT)) {
            throw new IllegalArgumentException("Invalid formatting characters in PowerShell request");
        }
        workspace.approveShell("Run PowerShell with host read and network access: " + request);
        workspace.resolve(cwd.toString(), false);
        if (!executable.toRealPath().equals(executable)) throw new IOException("PowerShell installation changed");
        var child = sandbox.start(workspace.root(), cwd,
                List.of(executable.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", command));
        try {
            child.getOutputStream().close();
            var capture = new FutureTask<>(() -> {
                try (var stream = child.getInputStream()) {
                    byte[] prefix = stream.readNBytes(51_200);
                    long extra = stream.transferTo(java.io.OutputStream.nullOutputStream());
                    return new String(prefix, UTF_8) + (extra > 0 ? "\n[truncated]" : "");
                }
            });
            Thread.startVirtualThread(capture);
            if (!child.waitFor(timeout, TimeUnit.MILLISECONDS)) throw new TimeoutException("PowerShell timed out");
            String output = capture.get(2, TimeUnit.SECONDS);
            int status = child.exitValue();
            Shell.checkLauncher(sandbox, status, output);
            return "exit_code=" + status + "\n" + output;
        } finally {
            ShellSandbox.stop(child);
        }
    }
}
