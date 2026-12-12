import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.mcp.McpClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Runs the Java client against Cordis and a built-in tool from a trusted upstream checkout. */
class BridgeSmoke {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !"--trust".equals(args[0])) {
            throw new IllegalArgumentException("Pass --trust <path to built upstream checkout>");
        }
        Path upstream = Path.of(args[1]).toRealPath();
        Path here = Path.of("dsh-node-bridge").toRealPath();
        Path tmp = Files.createTempDirectory("dsh-bridge-");
        try {
            var payload = tmp.resolve("payload");
            createRuntimeFixture(payload);
            var config = MAPPER.createObjectNode().put("upstream", upstream.toString());
            var plugins = config.putArray("plugins");
            var echoConfig = plugins.addObject().put("module", here.resolve("echo.mjs").toString())
                    .putObject("config").put("prefix", "Echo ");
            plugins.addObject().put("name", "disabled-and-missing").put("disabled", true);
            plugins.addObject().put("name", "@deepseek-ai/dsh-tool-workspace-dependencies")
                    .putObject("config").put("source", payload.toString());
            Path file = Files.writeString(tmp.resolve("config.json"), config.toString());
            var command = List.of("node", here.resolve("bridge.mjs").toString(), "--trust", file.toString(), "--watch-config");
            try (var client = new McpClient(command, tmp)) {
                Tool echo = find(client, "echo");
                String result = echo.execute(MAPPER.createObjectNode().put("text", "你好"));
                if (!result.equals("Echo 你好")) throw new AssertionError(result);
                try {
                    echo.execute(MAPPER.createObjectNode());
                    throw new AssertionError("Missing required parameter was accepted");
                } catch (IOException expected) {
                    if (!expected.getMessage().contains("text")) throw expected;
                }
                Tool deps = find(client, "load_workspace_dependencies");
                var output = MAPPER.readTree(deps.execute(MAPPER.createObjectNode()));
                if (!"1.2.3".equals(output.at("/pythonDistributions/demo").asText())) {
                    throw new AssertionError(output);
                }
                Files.writeString(file, "{}");
                try {
                    client.refresh();
                    throw new AssertionError("Invalid plugin configuration was accepted");
                } catch (IOException expected) {
                    if (!expected.getMessage().contains("Cordis configuration")) throw expected;
                }
                echoConfig.put("prefix", "Reload ");
                Files.writeString(file, config.toString());
                client.refresh();
                String updated = echo.execute(MAPPER.createObjectNode().put("text", "世界"));
                if (!"Reload 世界".equals(updated)) throw new AssertionError(updated);
                System.out.println("Passed Cordis echo, validation, named upstream tool and config reload.");
            }
        } finally {
            try (var entries = Files.walk(tmp)) {
                for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(entry);
            }
        }
    }

    private static Tool find(McpClient client, String name) {
        return client.tools().stream().filter(tool -> tool.name().equals("mcp__local__" + name))
                .findFirst().orElseThrow();
    }

    private static void createRuntimeFixture(Path payload) throws IOException {
        String os = System.getProperty("os.name");
        boolean windows = os.startsWith("Windows");
        String platform = windows ? "win32" : os.startsWith("Mac") ? "darwin" : "linux";
        String arch = "aarch64".equals(System.getProperty("os.arch")) ? "arm64" : "x64";
        var manifest = MAPPER.createObjectNode().put("desktopVersion", "test")
                .put("platform", platform).put("arch", arch).put("python", "3.12.0");
        manifest.putObject("pythonPackages").put("demo", "1.2.3");
        Path python = payload.resolve("dependencies/python");
        Files.createDirectories(python.resolve(windows ? "Lib/site-packages" : "lib/python3.12/site-packages"));
        Path path = python.resolve(windows ? "python.exe" : "bin/python3");
        Files.createDirectories(path.getParent());
        Files.createFile(path);
        Files.writeString(payload.resolve("runtime.json"), manifest.toString());
    }
}
