package io.github.zer0drv.dsh.plugin;

import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** One self-contained, independently disposable generation. */
final class PluginGeneration implements Plugin.Context, AutoCloseable {
    private final ArrayDeque<AutoCloseable> resources = new ArrayDeque<>();
    private final Map<String, Object> services = new LinkedHashMap<>();
    private boolean sealed;
    final Map<String, Tool> tools = new LinkedHashMap<>();

    PluginGeneration(Path directory) throws IOException {
        try (var paths = Files.list(directory)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList()) {
                load(path);
            }
        } catch (Exception | LinkageError | ServiceConfigurationError cause) {
            if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                close();
            } catch (IOException cleanup) {
                cause.addSuppressed(cleanup);
            }
            throw new IOException("Could not load plugins from " + directory + ": " + cause.getMessage(), cause);
        } finally {
            sealed = true;
        }
    }

    private void load(Path path) throws Exception {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Expected a regular plugin JAR: " + path);
        // A private copy avoids locking the original on Windows or reusing a cached old JAR URL.
        var copy = Files.createTempFile("dsh-plugin-", ".jar");
        resources.push(() -> Files.deleteIfExists(copy));
        Files.copy(path, copy, NOFOLLOW_LINKS, REPLACE_EXISTING);
        PluginDirectory.validate(copy);
        var loader = new PluginLoader(copy.toUri().toURL());
        resources.push(loader);
        for (var provider : ServiceLoader.load(Plugin.class, loader).stream().toList()) {
            if (provider.type().getClassLoader() != loader) throw new IOException("Provider must be in " + path);
            var plugin = provider.get();
            resources.push(plugin);
            plugin.start(this);
        }
        for (var provider : ServiceLoader.load(Tool.class, loader).stream().toList()) {
            if (provider.type().getClassLoader() != loader) throw new IOException("Tool must be in " + path);
            var tool = provider.get();
            if (tool instanceof AutoCloseable resource) resources.push(resource);
            register(tool);
        }
    }

    @Override
    public void provide(String name, Object service) {
        if (sealed) throw new IllegalStateException("Registration is closed");
        if (name.isBlank() || services.putIfAbsent(name, Objects.requireNonNull(service)) != null) {
            throw new IllegalArgumentException("Invalid or duplicate service: " + name);
        }
    }

    @Override
    public <T> T require(String name, Class<T> type) {
        Object service = services.get(name);
        if (service == null) throw new IllegalStateException("Missing plugin service: " + name);
        return type.cast(service);
    }

    @Override
    public void register(Tool tool) {
        if (sealed) throw new IllegalStateException("Registration is closed");
        String name = tool.name();
        if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}") || tools.putIfAbsent(name, tool) != null) {
            throw new IllegalArgumentException("Invalid or duplicate plugin tool name: " + name);
        }
    }

    @Override
    public void close() throws IOException {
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
            // Do not instantiate unrelated providers from the parent class path.
            return name.equals("META-INF/services/" + Tool.class.getName())
                    || name.equals("META-INF/services/" + Plugin.class.getName())
                    ? findResources(name) : super.getResources(name);
        }
    }
}
