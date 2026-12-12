package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class ShellSandboxTest {
    @TempDir Path area;

    static Tool shell(Path workspace, Predicate<String> approve, String sandbox) {
        return new WorkspaceTools(workspace, "danger-full-access", approve, sandbox).tools().stream()
                .filter(t -> t.name().equals("bash")).findFirst().orElseThrow();
    }

    static String run(Tool shell, String command) throws Exception {
        return shell.execute(MAPPER.createObjectNode().put("description", "Check shell sandbox").put("command", command));
    }

    @Test void hostMustChooseARecognizedRunner() {
        assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceTools(area, "danger-full-access", s -> true, "typo"));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkspaceTools(area, "danger-full-access", s -> true, "landlock:relative"));
    }

    @Test void selectingASandboxDoesNotGrantPermission() {
        for (String mode : new String[] { "read-only", "workspace-write", "danger-full-access" }) {
            Predicate<String> approve = "danger-full-access".equals(mode) ? null : s -> true;
            var registry = new WorkspaceTools(area, mode, approve, "bwrap");
            assertTrue(registry.tools().stream().noneMatch(t -> t.name().equals("bash")));
        }
    }

    @EnabledOnOs(OS.LINUX)
    @Test void userCanDeclineBeforeRunnerStarts() {
        var request = new AtomicReference<String>();
        var shell = shell(area, message -> {
            request.set(message);
            return false;
        }, "bwrap");
        assertThrows(SecurityException.class, () -> run(shell, "printf ok > marker"));
        assertTrue(request.get().contains("\"writeSandbox\":\"bwrap\""));
        assertTrue(request.get().contains("printf ok > marker"));
        assertFalse(Files.exists(area.resolve("marker")));
    }

    @EnabledOnOs(OS.LINUX)
    @Test void missingOrWorkspaceOwnedLauncherNeverExecutes() throws IOException {
        var script = area.resolve("runner");
        var shell = shell(area, s -> true, "landlock:" + script);
        assertThrows(IOException.class, () -> run(shell, "printf ok > marker"));
        Files.writeString(script, "#!/bin/sh\nprintf ran > probe\n");
        assertTrue(script.toFile().setExecutable(true));
        assertThrows(IOException.class, () -> run(shell, "printf ok > marker"));
        assertFalse(Files.exists(area.resolve("probe")));
        assertFalse(Files.exists(area.resolve("marker")));
    }

    @EnabledOnOs(OS.LINUX)
    @Test void partialLandlockFailsClosed() throws IOException {
        var script = area.resolve("legacy-runner");
        var cwd = Files.createDirectory(area.resolve("project"));
        Files.writeString(script, """
                #!/bin/sh
                if [ "$1" = --probe ]; then
                    echo 'landlock: partially enforced (older ABI)'
                    exit 0
                fi
                echo failed > marker
                """);
        assertTrue(script.toFile().setExecutable(true));
        var shell = shell(cwd, s -> true, "landlock:" + script);
        var failure = assertThrows(IOException.class, () -> run(shell, "printf ok > marker"));
        assertTrue(failure.getMessage().contains("Cannot enforce landlock"));
        assertFalse(Files.exists(cwd.resolve("marker")));
    }

    @EnabledOnOs(OS.LINUX)
    @Test void distinguishesLauncherFailureFromAnOrdinaryExitCode() throws Exception {
        var script = area.resolve("runner");
        var cwd = Files.createDirectory(area.resolve("project"));
        Files.writeString(script, """
                #!/bin/sh
                if [ "$1" = --probe ]; then
                    echo 'landlock: fully enforced'
                    exit 0
                fi
                if [ "$1" != --ro ] || [ "$2" != / ] || [ "$3" != --rw ] || [ "$4" != /dev/null ] ||
                   [ "$5" != --rw ] || [ "$6" != "$PWD" ] || [ "$7" != -- ]; then
                    echo 'invalid grants'
                    exit 1
                fi
                if [ -e refuse ]; then
                    echo 'landlock-run: grant failed' >&2
                else
                    echo 'tool returned 125'
                fi
                exit 125
                """);
        assertTrue(script.toFile().setExecutable(true));
        var shell = shell(cwd, s -> true, "landlock:" + script);
        assertEquals("exit_code=125\ntool returned 125\n", run(shell, "printf ok > marker"));
        Files.createFile(cwd.resolve("refuse"));
        IOException failure = assertThrows(IOException.class, () -> run(shell, "printf ok > marker"));
        assertTrue(failure.getMessage().contains("Native shell launcher failed"));
        assertFalse(Files.exists(cwd.resolve("marker")));
    }
}
