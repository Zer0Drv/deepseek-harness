package io.github.zer0drv.dsh.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.zer0drv.dsh.tools.ShellSandboxTest.run;
import static io.github.zer0drv.dsh.tools.ShellSandboxTest.shell;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit host integration check. Run on Linux with a real runner and the expected kernel capability. */
class NativeSandboxIT {
    public static class BuildArea implements TempDirFactory {
        @Override public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext context)
                throws IOException {
            return Files.createTempDirectory(Path.of("target").toRealPath(), "native-shell-");
        }
    }

    @TempDir(factory = BuildArea.class) Path area;

    @Test void enforcesWorkspaceWritesOrRefusesLaunchAsRequested() throws Exception {
        var selected = System.getProperty("dsh.test.sandbox", "bwrap");
        var root = Files.createDirectory(area.resolve("project with spaces"));
        var outside = Files.writeString(area.resolve("outside"), "unchanged");
        Files.createSymbolicLink(root.resolve("external-link"), outside);
        var tool = shell(root, s -> true, selected);
        String command = """
                printf local > inside || exit 10
                test "$(cat ../outside)" = unchanged || exit 11
                if (printf external > ../outside) 2>/dev/null; then exit 12; fi
                if (printf external > external-link) 2>/dev/null; then exit 13; fi
                if /bin/sh -c 'printf child > ../child' 2>/dev/null; then exit 14; fi
                echo isolated
                """;
        if (Boolean.getBoolean("dsh.test.refusal")) {
            IOException failure = assertThrows(IOException.class, () -> run(tool, command));
            assertTrue(failure.getMessage().startsWith("Cannot enforce"), failure::getMessage);
            assertFalse(Files.exists(root.resolve("inside")));
        } else {
            assertEquals("exit_code=0\nisolated\n", run(tool, command));
            assertEquals("local", Files.readString(root.resolve("inside")));
        }
        try (var registry = new WorkspaceTools(root, "danger-full-access", s -> true, selected, true)) {
            var persistent = PersistentShellTest.shell(registry);
            if (Boolean.getBoolean("dsh.test.refusal")) {
                assertThrows(IOException.class, () -> run(persistent, command));
                assertFalse(Files.exists(root.resolve("inside")));
            } else {
                assertTrue(run(persistent, "export TOKEN_FOR_TEST=retained").endsWith("[Command finished with exit code 0]"));
                assertEquals("isolated\nretained\n[Command finished with exit code 0]",
                        run(persistent, command + "printf '%s' \"$TOKEN_FOR_TEST\""));
            }
        }
        assertEquals("unchanged", Files.readString(outside));
        assertFalse(Files.exists(area.resolve("child")));
    }
}
