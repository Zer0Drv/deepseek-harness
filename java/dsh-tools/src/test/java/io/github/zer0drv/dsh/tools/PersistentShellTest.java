package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static io.github.zer0drv.dsh.tools.ShellSandboxTest.run;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PersistentShellTest {
    @TempDir Path root;

    @BeforeEach void bashRequired() {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
    }

    static Tool shell(WorkspaceTools registry) {
        return registry.tools().stream().filter(t -> t.name().equals("bash")).findFirst().orElseThrow();
    }

    @Test void keepsPerTurnStateAndApprovesEveryCommand() throws Exception {
        var approvals = new ArrayList<String>();
        Files.createDirectory(root.resolve("nested"));
        var registry = new WorkspaceTools(root, "danger-full-access", s -> {
            approvals.add(s);
            return !s.contains("not-approved");
        }, "off", true);
        Tool tool = shell(registry);
        try (registry) {
            assertEquals("\n[Command finished with exit code 0]", run(tool, "cd nested\nexport WORD='hello world'"));
            assertThrows(SecurityException.class, () -> run(tool, "printf not-approved > file"));
            assertFalse(Files.exists(root.resolve("nested/file")));
            assertEquals("nested:hello world\n[Command finished with exit code 1]",
                    run(tool, "printf '%s:%s' \"$(basename \"$PWD\")\" \"$WORD\"; false"));
            assertEquals(3, approvals.size());
            assertTrue(approvals.getFirst().contains("\"persistentShellState\":\"new\""));
            assertTrue(approvals.getLast().contains("\"persistentShellState\":\"retained\""));
        }
        assertThrows(IllegalStateException.class, () -> run(tool, "true"));
    }

    @Test void resetsAfterTimeoutOrProcessExit() throws Exception {
        try (var registry = new WorkspaceTools(root, "danger-full-access", s -> true, "off", true)) {
            var tool = shell(registry);
            assertTrue(run(tool, "exit 7").contains("[shell exited: code 7]"));
            run(tool, "export OLD='defined'");
            assertThrows(TimeoutException.class, () -> tool.execute(MAPPER.createObjectNode()
                    .put("description", "wait").put("command", "sleep 10").put("timeoutMs", 200)));
            assertTrue(run(tool, "printf '%s' \"${OLD:-reset}\"").startsWith("reset\n"));
        }
    }

    @Test void interruptStopsTheOldProcessBeforeTheNextCommand() throws Exception {
        try (var registry = new WorkspaceTools(root, "danger-full-access", s -> true, "off", true)) {
            var tool = shell(registry);
            var task = new FutureTask<>(() -> run(tool, "echo $$ > ready; exec sleep 15"));
            var worker = Thread.startVirtualThread(task);
            try {
                Path ready = root.resolve("ready");
                for (int i = 0; i < 300 && (!Files.exists(ready) || Files.size(ready) == 0); i++) {
                    Thread.sleep(10);
                }
                var child = ProcessHandle.of(Long.parseLong(Files.readString(ready).trim())).orElseThrow();
                worker.interrupt();
                var failure = assertThrows(ExecutionException.class, () -> task.get(4, TimeUnit.SECONDS));
                assertInstanceOf(InterruptedException.class, failure.getCause());
                assertFalse(child.isAlive());
                assertTrue(run(tool, "printf ok").startsWith("ok\n"));
            } finally {
                worker.interrupt();
            }
        }
    }

    @Test void drainsLargeOutputAndClosesInteractiveInput() throws Exception {
        try (var registry = new WorkspaceTools(root, "danger-full-access", s -> true, "off", true)) {
            var tool = shell(registry);
            var longOutput = run(tool, "printf '%070000d' 1");
            assertTrue(longOutput.length() < 52_000);
            assertTrue(longOutput.endsWith("[truncated]\n[Command finished with exit code 0]"));
            assertEquals("eof\n[Command finished with exit code 0]", run(tool, "read line || printf eof"));
        }
    }

    @Test void persistentModeNeverRevertsToUnconfined() throws Exception {
        try (var registry = new WorkspaceTools(root, "danger-full-access", s -> true,
                "landlock:" + root.resolve("missing"), true)) {
            var tool = shell(registry);
            assertThrows(IOException.class, () -> run(tool, "printf unsafe > marker"));
            assertFalse(Files.exists(root.resolve("marker")));
        }
    }
}
