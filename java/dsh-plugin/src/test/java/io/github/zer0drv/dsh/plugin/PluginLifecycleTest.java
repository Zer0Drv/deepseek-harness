package io.github.zer0drv.dsh.plugin;

import io.github.zer0drv.dsh.core.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class PluginLifecycleTest {
    @TempDir Path temp;

    @Test
    void managementIsLocalAndNeverRunsProviderCode() throws Exception {
        Path source = service("greeting");
        var manager = new PluginDirectory(temp.resolve("plugins"));
        assertEquals("hello.jar", manager.install(source));
        assertThrows(IOException.class, () -> manager.install(source));
        assertEquals("hello.jar.disabled", manager.disable("hello.jar"));
        assertThrows(IOException.class, () -> manager.install(source));
        assertEquals("hello.jar", manager.enable("hello.jar.disabled"));
        assertEquals(java.util.List.of("hello.jar"), manager.list());
        assertThrows(IOException.class, () -> manager.remove("../hello.jar"));
        assertThrows(IOException.class, () -> manager.remove("..\\hello.jar"));
        assertEquals("hello.jar", manager.remove("hello.jar"));
        assertTrue(manager.list().isEmpty());
        assertFalse(Files.exists(temp.resolve("events")));
        Path invalid = Files.writeString(temp.resolve("invalid.jar"), "not a plugin");
        assertThrows(IOException.class, () -> manager.install(invalid));
        assertTrue(manager.list().isEmpty());
        assertTrue(Files.exists(source));
    }

    @Test
    void atomicReloadPreservesPreviousOnFailureAndUnwindsInReverse() throws Exception {
        Path root = temp.resolve("plugins");
        var manager = new PluginDirectory(root);
        manager.install(service("one"));
        try (var plugins = new Plugins(root)) {
            var live = plugins.liveTools().getFirst();
            var args = Json.MAPPER.createObjectNode();
            assertEquals("one", live.execute(args));
            Files.copy(service("bad"), root.resolve("hello.jar"), REPLACE_EXISTING);
            assertThrows(IOException.class, plugins::reload);
            assertEquals("one", live.execute(args));
            Files.copy(service("two"), root.resolve("hello.jar"), REPLACE_EXISTING);
            plugins.reload();
            assertEquals("two", live.execute(args));
            manager.disable("hello.jar");
            plugins.reload();
            assertTrue(plugins.liveTools().isEmpty());
            assertThrows(IllegalStateException.class, () -> live.execute(args));
        }
        assertEquals("bad:client bad:service one:client one:service two:client two:service ",
                Files.readString(temp.resolve("events")));
    }

    @Test
    void inFlightLiveCallKeepsServicesUntilItReturns() throws Exception {
        Path root = temp.resolve("plugins");
        var manager = new PluginDirectory(root);
        manager.install(service("first"));
        try (var plugins = new Plugins(root)) {
            var live = plugins.liveTools().getFirst();
            var type = plugins.tools().getFirst().getClass();
            var entered = (CountDownLatch) type.getField("entered").get(null);
            var release = (CountDownLatch) type.getField("release").get(null);
            var call = new FutureTask<>(() -> live.execute(Json.MAPPER.createObjectNode().put("hold", true)));
            Thread.startVirtualThread(call);
            var reload = new FutureTask<>(() -> {
                plugins.reload();
                return true;
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                manager.disable("hello.jar");
                Thread.startVirtualThread(reload);
                assertThrows(TimeoutException.class, () -> reload.get(150, TimeUnit.MILLISECONDS));
                assertFalse(Files.exists(temp.resolve("events")));
            } finally {
                release.countDown();
            }
            assertEquals("first", call.get(5, TimeUnit.SECONDS));
            assertTrue(reload.get(5, TimeUnit.SECONDS));
            assertEquals("first:client first:service ", Files.readString(temp.resolve("events")));
        }
    }

    @Test
    void watcherNoticesReplacementAndReportsMalformedJar() throws Exception {
        Path root = temp.resolve("plugins");
        new PluginDirectory(root).install(service("first"));
        Path second = service("second");
        var errors = new LinkedBlockingQueue<IOException>();
        try (var plugins = new Plugins(root)) {
            var live = plugins.liveTools().getFirst();
            plugins.watch(errors::add);
            var args = Json.MAPPER.createObjectNode();
            Files.writeString(root.resolve("hello.jar"), "broken");
            assertNotNull(errors.poll(5, TimeUnit.SECONDS));
            assertEquals("first", live.execute(args));
            Files.copy(second, root.resolve("hello.jar"), REPLACE_EXISTING);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!"second".equals(live.execute(args)) && System.nanoTime() < end) Thread.sleep(20);
            assertEquals("second", live.execute(args));
        }
    }

    private Path service(String greeting) throws IOException {
        Path source = temp.resolve("Demo.java");
        Files.writeString(source, """
                import io.github.zer0drv.dsh.plugin.Plugin;
                import io.github.zer0drv.dsh.core.Tool;
                import io.github.zer0drv.dsh.core.Json;
                import com.fasterxml.jackson.databind.node.ObjectNode;
                import java.nio.file.*;
                import java.util.concurrent.CountDownLatch;
                public class Demo implements Plugin {
                    public void start(Context ctx) { ctx.provide("prefix", "%1$s"); }
                    private static void record(String value) throws Exception {
                        Files.writeString(Path.of(java.net.URI.create("%2$s")), "%1$s:" + value + " ",
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    }
                    public void close() throws Exception { record("service"); }
                    public static class Client implements Plugin, Tool {
                        public static final CountDownLatch entered = new CountDownLatch(1);
                        public static final CountDownLatch release = new CountDownLatch(1);
                        String prefix;
                        public void start(Context ctx) {
                            prefix = ctx.require("prefix", String.class);
                            if ("bad".equals(prefix)) throw new IllegalArgumentException("bad service");
                            ctx.register(this);
                        }
                        public String name() { return "hello"; }
                        public String description() { return prefix; }
                        public ObjectNode schema() { return Json.MAPPER.createObjectNode().put("type", "object"); }
                        public String execute(ObjectNode args) throws InterruptedException {
                            if (args.path("hold").asBoolean()) {
                                entered.countDown();
                                release.await();
                            }
                            return prefix;
                        }
                        public void close() throws Exception { record("client"); }
                    }
                }
                """.formatted(greeting, temp.resolve("events").toUri()));
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", cp, source.toString()));
        Path jarPath = temp.resolve("hello.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (String file : new String[]{"Demo.class", "Demo$Client.class"}) {
                jar.putNextEntry(new JarEntry(file));
                Files.copy(temp.resolve(file), jar);
            }
            jar.putNextEntry(new JarEntry("META-INF/services/" + Plugin.class.getName()));
            jar.write("Demo\nDemo$Client\n".getBytes(StandardCharsets.UTF_8));
        }
        return jarPath;
    }
}
