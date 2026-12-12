package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class PowerShellToolTest {
    @TempDir Path root;

    private static ObjectNode input(String command) {
        return MAPPER.createObjectNode().put("description", "Test local process").put("command", command);
    }

    private static Path fixture() {
        String command = java.io.File.separatorChar == '\\' ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", command);
    }

    @Test void requiresExplicitPermissionAndApproval() {
        assertThrows(IllegalArgumentException.class, () -> new PowerShellTool(root, "read-only", s -> true, "off"));
        assertThrows(IllegalArgumentException.class, () -> new PowerShellTool(root, "workspace-write", s -> true, "off"));
        assertThrows(IllegalArgumentException.class, () -> new PowerShellTool(root, "danger-full-access", null, "off"));
        var count = new AtomicInteger();
        var tool = new PowerShellTool(root, "danger-full-access", s -> {
            assertTrue(s.contains("Write-Output"));
            assertTrue(s.contains("PowerShell"));
            count.incrementAndGet();
            return false;
        }, "off", fixture());
        assertThrows(SecurityException.class, () -> tool.execute(input("Write-Output 1")));
        assertThrows(SecurityException.class, () -> tool.execute(input("Write-Output 2")));
        assertEquals(2, count.get());
    }

    @Test void rejectsInvalidOptionsBeforeApproval() {
        var tool = new PowerShellTool(root, "danger-full-access", s -> fail("Unexpected approval"), "off", fixture());
        assertThrows(IllegalArgumentException.class, () -> tool.execute(input(" ")));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(input("x").put("timeoutMs", 0)));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(input("x").put("sandbox", "off")));
        assertThrows(SecurityException.class, () -> tool.execute(input("x").put("workdir", "..")));
    }

    @Test void neverFallsBackWhenTheSandboxIsUnavailable() {
        String sandbox = "landlock:" + root.resolve("missing");
        if (!"Linux".equals(System.getProperty("os.name"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new PowerShellTool(root, "danger-full-access", s -> true, sandbox, fixture()));
        } else {
            var tool = new PowerShellTool(root, "danger-full-access", s -> true, sandbox, fixture());
            assertThrows(IOException.class, () -> tool.execute(input("Write-Output 1")));
        }
    }

    @Test void realPowerShellWhenInstalled() throws Exception {
        String binary = System.getProperty("dsh.test.pwsh");
        PowerShellTool tool;
        if (binary == null) {
            try {
                tool = new PowerShellTool(root, "danger-full-access", s -> true, "off");
            } catch (IllegalArgumentException missing) {
                assertTrue(missing.getMessage().contains("Install PowerShell 7"));
                return;
            }
        } else tool = new PowerShellTool(root, "danger-full-access", s -> true, "off", Path.of(binary));
        Files.createDirectory(root.resolve("sub"));
        String output = tool.execute(input("Write-Output 'hello'; Write-Output (Split-Path -Leaf (Get-Location)); exit 7")
                .put("workdir", "sub"));
        assertEquals("exit_code=7\nhello\nsub", output.strip().replace("\r\n", "\n"));
        var selected = tool;
        assertThrows(TimeoutException.class,
                () -> selected.execute(input("Start-Sleep -Seconds 15").put("timeoutMs", 100)));
    }
}
