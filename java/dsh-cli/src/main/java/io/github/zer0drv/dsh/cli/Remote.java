package io.github.zer0drv.dsh.cli;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/** An opt-in stdio relay to an already installed Java runtime. There is no remote bootstrap. */
@Command(name = "remote", mixinStandardHelpOptions = true,
        description = "Run a read-only profile on a trusted OpenSSH host. Supply input on stdin.")
public final class Remote implements Callable<Integer> {
    @Parameters(index = "0", paramLabel = "PROFILE", description = "headless, sdk or acp")
    String profile;

    @Option(names = "--host", required = true, description = "Preconfigured OpenSSH alias with a known host key")
    String host;

    @Option(names = "--jar", required = true, description = "Absolute path to the trusted remote dsh-java.jar")
    String jar;

    @Option(names = "--cwd", required = true, description = "Absolute remote POSIX workspace directory")
    String cwd;

    @Option(names = "--json", description = "Stream JSON events (headless only)")
    boolean json;

    @Option(names = "--demo", description = "Use the remote offline demo model")
    boolean demo;

    @Option(names = "--session-id", description = "Resume a remote session (headless only)")
    String sessionId;

    // Pass only the variables needed to start OpenSSH and use the local user's existing SSH agent.
    private static final Set<String> SSH_ENV = Set.of("HOME", "PATH", "USER", "LOGNAME", "SSH_AUTH_SOCK",
            "SYSTEMROOT", "WINDIR", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "PROGRAMDATA", "TEMP", "TMP");

    // The remote login shell joins SSH's command arguments. Never admit shell metacharacters.
    private static void requirePath(String path) {
        if (path == null || !path.startsWith("/") || path.length() > 4096) {
            throw new IllegalArgumentException("Expected an absolute remote POSIX path");
        }
        for (String segment : path.substring(1).split("/", -1)) {
            if (!segment.matches("[A-Za-z0-9_.-]{1,255}") || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("Expected a normalized path of letters, digits, dots, dashes or underscores");
            }
        }
    }

    ProcessBuilder process() {
        if (host == null || !host.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) {
            throw new IllegalArgumentException("Expected a configured SSH host alias");
        }
        if (!Set.of("headless", "sdk", "acp").contains(profile)) {
            throw new IllegalArgumentException("Choose headless, sdk or acp");
        }
        requirePath(cwd);
        requirePath(jar);
        if (!jar.endsWith("/dsh-java.jar") || jar.startsWith(cwd + "/") || jar.equals(cwd)) {
            throw new IllegalArgumentException("Choose an installed dsh-java.jar outside the workspace");
        }
        if (!profile.equals("headless") && (json || sessionId != null)) {
            throw new IllegalArgumentException("--json and --session-id require headless");
        }
        if (sessionId != null && !sessionId.matches("[A-Za-z0-9_][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException("Invalid session id");
        }

        var command = new ArrayList<>(List.of("ssh", "-T", "-a", "-x",
                "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "UpdateHostKeys=no",
                "-o", "ClearAllForwardings=yes", "-o", "Tunnel=no", "-o", "PermitLocalCommand=no",
                "-o", "ControlMaster=no", "-o", "ControlPath=none", "-o", "ConnectTimeout=15",
                "-o", "StdinNull=no", "-o", "ForkAfterAuthentication=no", "-o", "EscapeChar=none",
                "--", host, "java", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-jar", jar, profile, "--cwd", cwd, "--permission-mode", "read-only"));
        if (demo) command.add("--demo");
        if (json) command.add("--json");
        if (sessionId != null) command.addAll(List.of("--session-id", sessionId));
        if (profile.equals("headless")) command.add("-");
        var builder = new ProcessBuilder(command).inheritIO();
        builder.environment().keySet().removeIf(key -> !SSH_ENV.contains(key.toUpperCase(Locale.ROOT)));
        return builder;
    }

    @Override public Integer call() throws Exception {
        return waitFor(process().start());
    }

    static int waitFor(Process child) throws InterruptedException {
        var hook = new Thread(child::destroy, "dsh-remote-stop");
        Runtime runtime = Runtime.getRuntime();
        try {
            runtime.addShutdownHook(hook);
            return child.waitFor();
        } finally {
            try {
                runtime.removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // Shutdown has begun and the hook owns termination.
            }
            if (child.isAlive()) {
                child.destroy();
                if (!child.waitFor(2, TimeUnit.SECONDS)) {
                    child.destroyForcibly().waitFor();
                }
            }
        }
    }
}
