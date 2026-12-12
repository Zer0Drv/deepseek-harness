package io.github.zer0drv.dsh.plugin;

import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.jar.Attributes;
import java.util.jar.JarFile;

/**
 * Loads trusted, self-contained tool JARs. Class loaders separate dependencies,
 * but deliberately do not provide a security sandbox.
 */
public final class Plugins implements AutoCloseable {
    private final ArrayDeque<AutoCloseable> resources = new ArrayDeque<>();
    private final List<Tool> tools;
    private boolean closed;

    public Plugins(Path directory) throws IOException {
        var discovered = new ArrayList<Tool>();
        var names = new HashSet<String>();
        try (var paths = Files.list(directory)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList()) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Expected a regular plugin JAR: " + path);
                }
                try (var jar = new JarFile(path.toFile())) {
                    var manifest = jar.getManifest();
                    if (manifest != null && manifest.getMainAttributes().containsKey(Attributes.Name.CLASS_PATH)) {
                        throw new IOException("Bundle plugin dependencies inside the JAR: " + path);
                    }
                }
                var loader = new PluginLoader(path.toUri().toURL());
                resources.push(loader);
                for (Tool tool : ServiceLoader.load(Tool.class, loader)) {
                    if (tool.getClass().getClassLoader() != loader) {
                        throw new IOException("Provider must be packaged in " + path);
                    }
                    if (tool instanceof AutoCloseable resource) resources.push(resource);
                    String name = tool.name();
                    if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}") || !names.add(name)) {
                        throw new IOException("Invalid or duplicate plugin tool name: " + name);
                    }
                    discovered.add(tool);
                }
            }
            tools = List.copyOf(discovered);
        } catch (IOException | RuntimeException | LinkageError | ServiceConfigurationError cause) {
            try {
                close();
            } catch (IOException cleanup) {
                cause.addSuppressed(cleanup);
            }
            throw new IOException("Could not load plugins from " + directory + ": " + cause.getMessage(), cause);
        }
    }

    public synchronized List<Tool> tools() {
        if (closed) throw new IllegalStateException("Plugin directory is closed");
        return tools;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException failures = null;
        while (!resources.isEmpty()) {
            try {
                resources.pop().close();
            } catch (Exception | LinkageError cause) {
                if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
                if (failures == null) failures = new IOException("Plugin cleanup failed");
                failures.addSuppressed(cause);
            }
        }
        if (failures != null) throw failures;
    }

    private static final class PluginLoader extends URLClassLoader {
        PluginLoader(URL jar) {
            super(new URL[]{jar}, Tool.class.getClassLoader());
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            // Keep the host Tool type, but do not instantiate unrelated providers from its class path.
            return name.equals("META-INF/services/" + Tool.class.getName())
                    ? findResources(name) : super.getResources(name);
        }
    }
}
