package io.github.zer0drv.dsh.plugin;

import io.github.zer0drv.dsh.core.Json;
import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PluginsTest {
    @TempDir Path directory;

    @Test
    void loadInvokeAndDisposeThirdPartyJar() throws Exception {
        buildPlugin();
        Tool tool;
        var plugins = new Plugins(directory);
        try (plugins) {
            assertEquals(1, plugins.tools().size());
            tool = plugins.tools().getFirst();
            assertNotSame(Tool.class.getClassLoader(), tool.getClass().getClassLoader());
            assertEquals("world", tool.execute(Json.MAPPER.createObjectNode().put("message", "world")));
        }
        plugins.close();
        assertThrows(IllegalStateException.class, plugins::tools);
        assertEquals(1, tool.getClass().getField("closed").getInt(tool));
        Files.delete(directory.resolve("echo.jar"));
    }

    @Test
    void duplicateRejectsWholeDirectoryAndReleasesBothJars() throws Exception {
        buildPlugin();
        Files.copy(directory.resolve("echo.jar"), directory.resolve("duplicate.jar"));
        var failure = assertThrows(IOException.class, () -> new Plugins(directory));
        assertTrue(failure.getMessage().contains("duplicate plugin tool name"));
        Files.delete(directory.resolve("duplicate.jar"));
        Files.delete(directory.resolve("echo.jar"));
    }

    private void buildPlugin() throws Exception {
        var source = directory.resolve("ExampleTool.java");
        Files.writeString(source, """
                import io.github.zer0drv.dsh.core.Tool;
                import com.fasterxml.jackson.databind.node.ObjectNode;
                import com.fasterxml.jackson.databind.node.JsonNodeFactory;
                public class ExampleTool implements Tool, AutoCloseable {
                    public int closed;
                    public String name() { return "echo"; }
                    public String description() { return "Repeat text"; }
                    public ObjectNode schema() { return JsonNodeFactory.instance.objectNode().put("type", "object"); }
                    public String execute(ObjectNode input) { return input.path("message").asText(); }
                    public void close() { closed++; }
                }
                """);
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", cp, source.toString()));
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve("echo.jar")))) {
            jar.putNextEntry(new JarEntry("ExampleTool.class"));
            Files.copy(directory.resolve("ExampleTool.class"), jar);
            jar.putNextEntry(new JarEntry("META-INF/services/" + Tool.class.getName()));
            jar.write("ExampleTool\n".getBytes(StandardCharsets.UTF_8));
        }
    }
}
