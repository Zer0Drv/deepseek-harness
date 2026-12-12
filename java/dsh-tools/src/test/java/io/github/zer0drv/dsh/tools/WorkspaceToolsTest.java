package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.security.Workspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkspaceToolsTest {
    @TempDir Path dir;

    private static Tool tool(WorkspaceTools registry, String name) {
        return registry.tools().stream().filter(t -> name.equals(t.name())).findFirst().orElseThrow();
    }

    private String call(String name, ObjectNode input) throws Exception {
        return tool(registry(), name).execute(input);
    }

    private WorkspaceTools registry;
    private WorkspaceTools registry() {
        if (registry == null) registry = new WorkspaceTools(dir, "workspace-write", s -> true);
        return registry;
    }

    private static ObjectNode file(String path) {
        return MAPPER.createObjectNode().put("file_path", path);
    }

    @Test void exposesOnlyAvailableTools() {
        var registry = new WorkspaceTools(dir, "read-only", s -> true);
        assertEquals(Set.of("list", "read", "grep", "glob"),
                registry.tools().stream().map(Tool::name).collect(Collectors.toSet()));
        assertThrows(SecurityException.class, () -> new Workspace(dir, null, null).resolve("x", true));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceTools(dir, "unknown", s -> true));
        assertTrue(new WorkspaceTools(dir, "danger-full-access", null).tools().stream()
                .noneMatch(t -> t.name().equals("bash")));
    }

    @Test void rejectsInvalidParametersAndBadWindow() throws Exception {
        Files.writeString(dir.resolve("test"), "a\nb\nc");
        assertThrows(IllegalArgumentException.class, () -> call("read", file("test").put("offset", 0)));
        assertThrows(IllegalArgumentException.class, () -> call("read", file("test").put("offset", "1")));
        assertThrows(IllegalArgumentException.class, () -> call("read", file("test").put("limit", Long.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> call("read", file("test").put("excess", true)));
        assertThrows(IllegalArgumentException.class, () -> call("write", file("test")));
        assertEquals("2\tb\n[more at offset 3]", call("read", file("test").put("offset", 2).put("limit", 1)));
    }

    @Test void observesBeforeWritingAndDetectsVersions() throws Exception {
        Path path = Files.writeString(dir.resolve("file"), "old");
        var write = file("file").put("content", "new");
        assertThrows(IOException.class, () -> call("write", write));
        call("read", file("file"));
        Files.writeString(path, "external edit");
        assertThrows(IOException.class, () -> call("write", write));
        assertEquals("external edit", Files.readString(path));
        call("read", file("file"));
        call("write", write);
        assertEquals("new", Files.readString(path));
        assertThrows(IOException.class, () -> tool(new WorkspaceTools(dir, "workspace-write", null), "write").execute(write));
    }

    @Test void writesNewFilesAndRequiresAnUnambiguousMatch() throws Exception {
        call("write", file("nested/file").put("content", "a a"));
        var edit = file("nested/file").put("old_string", "a").put("new_string", "汉字");
        assertThrows(IllegalArgumentException.class, () -> call("edit", edit));
        call("edit", edit.put("replace_all", true));
        assertEquals("汉字 汉字", Files.readString(dir.resolve("nested/file")));
    }

    @Test void blocksTraversalAndProtectedPaths() throws Exception {
        for (String path : new String[]{"../secret", ".git/HEAD", ".env", "nested/.ssh/key", "nested/../foo",
                dir.getParent().toString()}) {
            assertThrows(SecurityException.class, () -> call("write", file(path).put("content", "forbidden")));
        }
        var privateFile = Files.writeString(dir.resolve(".env.local"), "EXAMPLE");
        assertThrows(SecurityException.class, () -> call("read", file(privateFile.toString())));
        assertEquals("", call("list", MAPPER.createObjectNode()));
        assertEquals("", call("grep", MAPPER.createObjectNode().put("pattern", "EXAMPLE")));
    }

    @Test void excludesLinks(@TempDir Path other) throws Exception {
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("unix"));
        Files.createSymbolicLink(dir.resolve("link"), other);
        var external = Files.writeString(other.resolve("example"), "outside");
        Files.createLink(dir.resolve("hard"), external);
        for (var name : new String[]{"link/example", "hard"}) {
            assertThrows(SecurityException.class, () -> call("read", file(name)));
            assertThrows(SecurityException.class, () -> call("write", file(name).put("content", "changed")));
        }
        assertEquals("", call("grep", MAPPER.createObjectNode().put("pattern", "outside")));
        assertEquals("outside", Files.readString(external));
    }

    @Test void boundedGlobAndRegex() throws Exception {
        Files.writeString(dir.resolve("a.java"), "abc");
        Files.writeString(Files.createDirectory(dir.resolve("src")).resolve("b.kt"), "hello\nabc42");
        Files.writeString(dir.resolve("c.txt"), "abc42");
        assertEquals("a.java\nsrc/b.kt",
                call("glob", MAPPER.createObjectNode().put("pattern", "**/*.{java,kt}")));
        assertEquals("src/b.kt:2:abc42",
                call("grep", MAPPER.createObjectNode().put("pattern", "abc[0-9]+").put("include", "*.kt")));
    }

    @Test void patchPreflightsAndMoves() throws Exception {
        var patch = MAPPER.createObjectNode();
        assertThrows(SecurityException.class, () -> call("apply_patch", patch.put("input", """
                *** Begin Patch
                *** Add File: new
                +first
                *** Add File: ../outside
                +second
                *** End Patch
                """)));
        assertFalse(Files.exists(dir.resolve("new")));
        Files.writeString(dir.resolve("old"), "first\nsecond\n");
        call("read", file("old"));
        call("apply_patch", patch.put("input", """
                *** Begin Patch
                *** Update File: old
                *** Move to: new
                @@
                 first
                -second
                +replacement
                *** Add File: another
                +created
                *** End Patch
                """));
        assertEquals("first\nreplacement\n", Files.readString(dir.resolve("new")));
        assertFalse(Files.exists(dir.resolve("old")));
        assertEquals("created\n", Files.readString(dir.resolve("another")));
        call("apply_patch", patch.put("input", "*** Begin Patch\n*** Delete File: another\n*** End Patch"));
        assertFalse(Files.exists(dir.resolve("another")));
    }

    @Test void conflictingPatchPathsDoNotCommit() {
        var patch = MAPPER.createObjectNode().put("input", """
                *** Begin Patch
                *** Add File: first
                +created
                *** Add File: first/next
                +content
                *** End Patch
                """);
        assertThrows(IllegalArgumentException.class, () -> call("apply_patch", patch));
        assertFalse(Files.exists(dir.resolve("first")));
    }

    @Test void skipsBinaryAndRejectsAmbiguousPatch() throws Exception {
        Files.write(dir.resolve("binary"), new byte[]{1, 0, 42});
        assertThrows(IOException.class, () -> call("read", file("binary")));
        Files.writeString(dir.resolve("data"), "same\nsame\nsame\n");
        call("read", file("data"));
        var patch = MAPPER.createObjectNode().put("input", """
                *** Begin Patch
                *** Update File: data
                @@
                 same
                -same
                +changed
                *** End Patch
                """);
        assertThrows(IllegalArgumentException.class, () -> call("apply_patch", patch));
        assertEquals("same\nsame\nsame\n", Files.readString(dir.resolve("data")));
    }

    @Test void interruptedShellReleasesItsProcess() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
        var shell = tool(new WorkspaceTools(dir, "danger-full-access", s -> true), "bash");
        var args = MAPPER.createObjectNode().put("command", "echo $$ > shell.pid; exec sleep 15")
                .put("description", "Wait for cancellation");
        var task = new FutureTask<>(() -> shell.execute(args));
        var worker = Thread.startVirtualThread(task);
        var pid = dir.resolve("shell.pid");
        try {
            for (int i = 0; i < 200 && (!Files.exists(pid) || Files.size(pid) == 0); i++) {
                Thread.sleep(10);
            }
            var handle = ProcessHandle.of(Long.parseLong(Files.readString(pid).trim())).orElseThrow();
            worker.interrupt();
            var failure = assertThrows(ExecutionException.class, () -> task.get(3, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            handle.onExit().get(3, TimeUnit.SECONDS);
            assertFalse(handle.isAlive());
        } finally {
            worker.interrupt();
        }
    }

    @Test void requiresPerCallShellApproval() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
        var approvals = new AtomicInteger();
        var registry = new WorkspaceTools(dir, "danger-full-access", request -> {
            assertTrue(request.contains("printf"));
            return approvals.getAndIncrement() == 0;
        });
        var args = MAPPER.createObjectNode().put("command", "printf 'ok'").put("description", "Test");
        assertEquals("exit_code=0\nok", tool(registry, "bash").execute(args));
        assertThrows(SecurityException.class, () -> tool(registry, "bash").execute(args));
        assertEquals(2, approvals.get());
    }

    @Test void enforcesShellDeadline() {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
        var registry = new WorkspaceTools(dir, "danger-full-access", s -> true);
        var args = MAPPER.createObjectNode().put("command", "sleep 10").put("description", "Sleep").put("timeoutMs", 100);
        long start = System.nanoTime();
        assertThrows(TimeoutException.class, () -> tool(registry, "bash").execute(args));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
    }
}
