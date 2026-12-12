package io.github.zer0drv.dsh.plugin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Path;
import java.nio.file.WatchService;
import java.util.List;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

import static java.nio.file.StandardWatchEventKinds.*;

/**
 * Loads trusted, self-contained tool JARs. Class loaders separate dependencies,
 * but deliberately do not provide a security sandbox.
 */
public final class Plugins implements AutoCloseable {
    private final Path directory;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private PluginGeneration current;
    private WatchService watcher;

    public Plugins(Path directory) throws IOException {
        this.directory = PluginDirectory.checkedDirectory(directory);
        current = new PluginGeneration(this.directory);
    }

    /** Direct handles for clients that keep this generation for the lifetime of their work. */
    public List<Tool> tools() {
        lock.readLock().lock();
        try {
            return List.copyOf(active().tools.values());
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Handles keep their name, but dispatch to the latest successful generation. */
    public List<Tool> liveTools() {
        lock.readLock().lock();
        try {
            return active().tools.keySet().stream().<Tool>map(LiveTool::new).toList();
        } finally {
            lock.readLock().unlock();
        }
    }

    private PluginGeneration active() {
        if (current == null) throw new IllegalStateException("Plugin directory is closed");
        return current;
    }

    /** Stage first, then wait for running live calls before swapping and disposing old providers. */
    public synchronized void reload() throws IOException {
        var previous = active();
        var next = new PluginGeneration(PluginDirectory.checkedDirectory(directory));
        lock.writeLock().lock();
        try {
            current = next;
        } finally {
            lock.writeLock().unlock();
        }
        previous.close();
    }

    public synchronized void watch(Consumer<IOException> onFailure) throws IOException {
        active();
        if (watcher != null) throw new IllegalStateException("Already watching plugins");
        var service = directory.getFileSystem().newWatchService();
        try {
            directory.register(service, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
            watcher = service;
            Thread.ofVirtual().name("dsh-plugin-watcher").start(() -> observe(service, onFailure));
        } catch (IOException | RuntimeException failure) {
            service.close();
            throw failure;
        }
    }

    private void observe(WatchService service, Consumer<IOException> onFailure) {
        try {
            while (true) {
                var key = service.take();
                Thread.sleep(150); // Coalesce editor writes and rename events.
                boolean changed = key.pollEvents().stream().anyMatch(event ->
                        event.kind() == OVERFLOW || event.context().toString().endsWith(".jar"));
                if (!key.reset()) {
                    onFailure.accept(new IOException("Plugin directory unavailable"));
                    return;
                }
                if (changed) {
                    try {
                        synchronized (this) {
                            if (current == null) return;
                            reload();
                        }
                    } catch (IOException failure) {
                        onFailure.accept(failure);
                    }
                }
            }
        } catch (ClosedWatchServiceException ignored) {
            // Owner closed.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (current == null) return;
        var previous = current;
        lock.writeLock().lock();
        try {
            current = null;
        } finally {
            lock.writeLock().unlock();
        }
        try (previous) {
            if (watcher != null) watcher.close();
        }
    }

    private final class LiveTool implements Tool {
        private final String name;

        LiveTool(String name) { this.name = name; }

        @Override
        public String name() { return name; }

        private Tool target() {
            Tool tool = active().tools.get(name);
            if (tool == null) throw new IllegalStateException("Plugin tool unloaded: " + name);
            return tool;
        }

        @Override
        public String description() {
            lock.readLock().lock();
            try { return target().description(); }
            finally { lock.readLock().unlock(); }
        }

        @Override
        public ObjectNode schema() {
            lock.readLock().lock();
            try { return target().schema().deepCopy(); }
            finally { lock.readLock().unlock(); }
        }

        @Override
        public String execute(ObjectNode input) throws Exception {
            lock.readLock().lockInterruptibly();
            try { return target().execute(input); }
            finally { lock.readLock().unlock(); }
        }
    }
}
