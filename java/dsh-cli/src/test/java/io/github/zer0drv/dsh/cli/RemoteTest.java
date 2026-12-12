package io.github.zer0drv.dsh.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** Never starts SSH. The local Java fixture consumes exactly the selected profile's arguments. */
class RemoteTest {
    @TempDir Path directory;

    private static Remote parse(String profile, String... args) {
        var command = new Remote();
        var input = new ArrayList<>(List.of(profile, "--host", "build-1", "--jar", "/opt/dsh/dsh-java.jar",
                "--cwd", "/srv/project"));
        input.addAll(List.of(args));
        new CommandLine(command).parseArgs(input.toArray(String[]::new));
        return command;
    }

    @Test void fixedReadOnlyInvocationHasNoTtyOrForwarding() {
        var plan = parse("headless", "--session-id", "session-123", "--json").process();
        var command = plan.command();
        assertEquals("ssh", command.getFirst());
        assertTrue(command.containsAll(List.of("-T", "-a", "-x", "BatchMode=yes", "StrictHostKeyChecking=yes",
                "ClearAllForwardings=yes", "ControlPath=none", "UpdateHostKeys=no", "PermitLocalCommand=no")));
        assertEquals(List.of("build-1", "java", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                        "-jar", "/opt/dsh/dsh-java.jar", "headless", "--cwd",
                        "/srv/project", "--permission-mode", "read-only", "--json", "--session-id", "session-123", "-"),
                command.subList(command.indexOf("--") + 1, command.size()));
        assertFalse(plan.environment().containsKey("DEEPSEEK_API_KEY"));
        assertFalse(plan.environment().containsKey("GH_TOKEN"));
        assertEquals(ProcessBuilder.Redirect.INHERIT, plan.redirectInput());
        assertEquals(ProcessBuilder.Redirect.INHERIT, plan.redirectOutput());
        assertEquals(ProcessBuilder.Redirect.INHERIT, plan.redirectError());
        assertFalse(plan.redirectErrorStream());
    }

    @Test void rejectsOptionInjectionAndOutOfScopeProfiles() {
        for (String profile : List.of("web", "plugin", "jobs", "shell", "headless;")) {
            assertThrows(IllegalArgumentException.class, () -> parse(profile).process());
        }
        for (String host : List.of("", "-x", "user@server", "host:22", "a b", "dev\n", "dev;")) {
            var invalid = parse("headless");
            invalid.host = host;
            assertThrows(IllegalArgumentException.class, invalid::process);
        }
        assertThrows(CommandLine.ParameterException.class, () -> parse("headless", "user prompt"));
        assertThrows(CommandLine.ParameterException.class, () -> parse("sdk", "--permission-mode", "workspace-write"));
        assertThrows(IllegalArgumentException.class, () -> parse("sdk", "--session-id", "x").process());
        assertThrows(IllegalArgumentException.class, () -> parse("acp", "--json").process());
        assertThrows(IllegalArgumentException.class, () -> parse("headless", "--session-id", "a b").process());
    }

    @Test void rejectsRelativeRootTraversalAndUntrustedJarPaths() {
        for (String path : List.of("project", "/", "/a/../project", "/a//b", "/a/b c", "/a/.", "/a/\n",
                "/path$", "/a'", "/a;", "/a&b", "/a*", "/a:/b")) {
            var invalid = parse("headless");
            invalid.cwd = path;
            assertThrows(IllegalArgumentException.class, invalid::process, path);
        }
        for (String jar : List.of("/opt/program.jar", "/srv/project/dsh-java.jar", "/x/../dsh-java.jar",
                "dsh-java.jar", "/x y/dsh-java.jar")) {
            var invalid = parse("headless");
            invalid.jar = jar;
            assertThrows(IllegalArgumentException.class, invalid::process, jar);
        }
    }

    private ProcessBuilder simulate(Remote remote) {
        var plan = remote.process();
        var command = plan.command();
        var profileArgs = new ArrayList<>(command.subList(command.indexOf(remote.jar) + 1, command.size()));
        profileArgs.set(profileArgs.indexOf("--cwd") + 1, directory.toString());
        var local = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElseThrow(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                command.get(command.indexOf("java") + 1), command.get(command.indexOf("java") + 2),
                Main.class.getName(), profileArgs.removeFirst(), "--home", directory.resolve("home").toString()));
        local.addAll(profileArgs);
        return plan.command(local);
    }

    private String simulate(Remote remote, String input, int expected) throws Exception {
        var source = Files.writeString(directory.resolve("stdin"), input, UTF_8);
        var sink = directory.resolve("stdout");
        var error = directory.resolve("stderr");
        var child = simulate(remote).redirectInput(source.toFile()).redirectOutput(sink.toFile())
                .redirectError(error.toFile()).start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(expected, Remote.waitFor(child), () -> read(error));
            return Files.readString(sink);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private String read(Path file) {
        try { return Files.readString(file); }
        catch (IOException e) { return e.toString(); }
    }

    @Test void streamsHeadlessPromptByStdinAndPreservesErrors() throws Exception {
        var plan = parse("headless", "--demo");
        assertEquals("[Demo] 你好\nsecond line", simulate(plan, "你好\nsecond line\n", 0).strip());
        assertEquals("", simulate(plan, "", 1));
        var lines = simulate(parse("headless", "--demo", "--json"), "task", 0).lines().toList();
        assertEquals("session", MAPPER.readTree(lines.getFirst()).path("type").asText());
        assertEquals("[Demo] task", MAPPER.readTree(lines.getLast()).path("text").asText());
    }

    @Test void transportsSdkAndAcpHandshakesAsUnmodifiedFrames() throws Exception {
        for (var profile : List.of("sdk", "acp")) {
            String response = simulate(parse(profile, "--demo"), """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1}}
                    {"jsonrpc":"2.0","id":2,"method":"shutdown"}
                    """, 0);
            var lines = response.lines().toList();
            assertEquals(2, lines.size());
            JsonNode handshake = MAPPER.readTree(lines.getFirst()).path("result");
            if (profile.equals("sdk")) assertTrue(handshake.has("serverInfo"));
            else assertEquals(1, handshake.path("protocolVersion").asInt());
            assertEquals(2, MAPPER.readTree(lines.getLast()).path("id").asInt());
        }
    }
}
