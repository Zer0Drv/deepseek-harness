package io.github.zer0drv.dsh.server;

import io.github.zer0drv.dsh.core.Harness;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Runs the repository's Web profile with a Java Agent registered as a Cordis provider. */
public final class OriginalWeb {
    private OriginalWeb() {}

    private static Path root() throws IOException {
        Path start = Path.of(System.getenv().getOrDefault("DSH_UPSTREAM", ".")).toRealPath();
        for (Path path = start; path != null; path = path.getParent()) {
            if (Files.isRegularFile(path.resolve("java/dsh-web-bridge/original.patch.yml"))) return path;
        }
        throw new IOException("Set DSH_UPSTREAM to the root of the source checkout for --ui original.");
    }

    /** Serve the original UI on the requested port. The Java API uses a private, OS-assigned port. */
    public static int run(Harness agent, Path cwd, Path home, int port, boolean demo,
                          boolean stopOnEof, boolean browsePicker) throws Exception {
        Path root = root();
        Path launcher = root.resolve("apps/cli/lib/bin.js");
        if (!Files.isRegularFile(launcher) || !Files.isRegularFile(root.resolve("apps/web/dist/index.html"))) {
            throw new IOException("Original Web assets missing. Run pnpm run build in " + root
                    + " or select --ui compact.");
        }
        var command = new ArrayList<>(List.of("node", launcher.toString(), "web",
                "--patch", root.resolve("java/dsh-web-bridge/original.patch.yml").toString()));
        if (browsePicker) {
            command.add("--patch");
            command.add(root.resolve("apps/web/tests/pin-browse-picker.overlay.yml").toString());
        }
        command.addAll(List.of("--host", "127.0.0.1", "--port", Integer.toString(port), "--no-open"));
        var builder = new ProcessBuilder(command).directory(cwd.toFile())
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("DSH_HOME", home.resolve("original-web").toString());
        builder.environment().put("DSH_PERMISSION_MODE", "read-only");
        builder.environment().remove("DEEPSEEK_API_KEY");
        builder.environment().remove("OPENAI_API_KEY");
        try (var service = new WebServer(agent, cwd, 0, demo)) {
            int privatePort = service.start();
            var handshake = MAPPER.createObjectNode().put("port", privatePort).put("cookie", service.cookie())
                    .put("cwd", cwd.toString()).put("demo", demo).put("model", agent.model());
            handshake.set("models", MAPPER.valueToTree(agent.models()));
            Process child = builder.start();
            Thread shutdown = new Thread(() -> stop(child), "original-web-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                var pipe = child.getOutputStream();
                pipe.write(MAPPER.writeValueAsBytes(handshake));
                pipe.write('\n');
                pipe.flush();
                if (stopOnEof) {
                    Thread.startVirtualThread(() -> {
                        try {
                            System.in.transferTo(OutputStream.nullOutputStream());
                        } catch (IOException lostParent) {
                            // Treat loss of the parent command pipe as shutdown.
                        }
                        stop(child);
                    });
                }
                return child.waitFor();
            } finally {
                stop(child);
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException shuttingDown) {
                    // The registered hook is already running during JVM shutdown.
                }
            }
        }
    }

    private static void stop(Process child) {
        if (!child.isAlive()) return;
        try {
            child.getOutputStream().close();
            if (child.waitFor(4, TimeUnit.SECONDS)) return;
            child.destroy();
            if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
        } catch (IOException e) {
            child.destroyForcibly();
        } catch (InterruptedException e) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
