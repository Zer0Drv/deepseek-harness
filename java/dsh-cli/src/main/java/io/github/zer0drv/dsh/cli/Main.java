package io.github.zer0drv.dsh.cli;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.acp.AcpServer;
import io.github.zer0drv.dsh.agent.Agent;
import io.github.zer0drv.dsh.agent.Attachment;
import io.github.zer0drv.dsh.agent.DemoModel;
import io.github.zer0drv.dsh.agent.ProjectContext;
import io.github.zer0drv.dsh.plugin.Goals;
import io.github.zer0drv.dsh.tools.PowerShellTool;
import io.github.zer0drv.dsh.core.Model;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.llm.Providers;
import io.github.zer0drv.dsh.plugin.PluginDirectory;
import io.github.zer0drv.dsh.plugin.Planning;
import io.github.zer0drv.dsh.server.OriginalWeb;
import io.github.zer0drv.dsh.security.ShellSandbox;
import io.github.zer0drv.dsh.mcp.McpClient;
import io.github.zer0drv.dsh.plugin.Plugins;
import io.github.zer0drv.dsh.sdk.SdkServer;
import io.github.zer0drv.dsh.server.WebServer;
import io.github.zer0drv.dsh.session.Sessions;
import io.github.zer0drv.dsh.workflow.Workflow;
import io.github.zer0drv.dsh.plugin.Skills;
import io.github.zer0drv.dsh.tools.LspTool;
import picocli.CommandLine;
import picocli.CommandLine.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.function.Predicate;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

@Command(name = "dsh", version = "DSH Java 0.2.0-SNAPSHOT", mixinStandardHelpOptions = true,
        description = "Local coding assistant for Java 21. Use --demo to run without network access.",
        subcommands = {Main.Headless.class, Main.Web.class, Main.Sdk.class, Main.Acp.class,
                Main.Transcript.class, Main.Batch.class, Main.Queue.class, Main.Plugin.class, Main.Goal.class, Remote.class})
public final class Main implements Runnable {
    @Spec CommandLine.Model.CommandSpec spec;
    public void run() { spec.commandLine().usage(System.out); }

    public static void main(String[] args) {
        // JDK 21 may still select the Windows ANSI code page when stdout is piped.
        // All CLI, SDK and ACP streams have a UTF-8 contract independent of the host locale.
        if (!System.out.charset().equals(StandardCharsets.UTF_8))
            System.setOut(new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8));
        if (!System.err.charset().equals(StandardCharsets.UTF_8))
            System.setErr(new java.io.PrintStream(System.err, true, StandardCharsets.UTF_8));
        if (args.length > 1 && args[0].equals("--profile")) args = Arrays.copyOfRange(args, 1, args.length);
        var cli = new CommandLine(new Main());
        cli.setExecutionExceptionHandler((e, command, result) -> {
            System.err.println("dsh: " + Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
            return e instanceof InterruptedException ? 130 : 1;
        });
        System.exit(cli.execute(args));
    }

    static class Storage {
        @Option(names = "--home", description = "Session storage (DSH_JAVA_HOME, default ~/.dsh-java)")
        Path home = Path.of(System.getenv().getOrDefault("DSH_JAVA_HOME",
                Path.of(System.getProperty("user.home"), ".dsh-java").toString()));
        @Option(names = "--cwd", description = "Local workspace directory")
        Path cwd = Path.of(".");
    }

    static class RuntimeOptions extends Storage {
        @Option(names = "--demo", description = "Offline echo model. Send /list to exercise the real list tool.")
        boolean demo;
        @Option(names = "--provider", description = "deepseek (default) or openai. Overrides DSH_PROVIDER.")
        String provider;
        @Option(names = "--model", description = "Model on the selected provider")
        String model;
        @Option(names = "--effort", defaultValue = "high", description = "Reasoning effort: off, low, high, max")
        String effort;
        @Option(names = "--max-steps", defaultValue = "24", description = "Maximum model requests per turn")
        int maxSteps;

        Agent agent() { return agent("read-only", null, List.of(), "off", false); }

        Agent agent(String mode, Predicate<String> approve, List<Tool> extensions, String sandbox, boolean persist) {
            return agent(new Sessions(home), mode, approve, extensions, sandbox, persist);
        }

        Agent agent(Sessions sessions, String mode, Predicate<String> approve, List<Tool> extensions,
                    String sandbox, boolean persist) {
            String route = demo ? "demo" : Providers.name(provider);
            String name = demo ? "demo" : Providers.model(route, model);
            if (!Set.of("off", "low", "high", "max").contains(effort))
                throw new IllegalArgumentException("Choose --effort off, low, high or max");
            Model adapter = demo ? new DemoModel() : Providers.select(route, name, effort);
            var available = new LinkedHashSet<>(List.of(name));
            if (route.equals("deepseek")) available.addAll(List.of("deepseek-flash", "deepseek-v4-flash"));
            var routing = new Agent.Routing(name, effort, List.copyOf(available),
                    (selected, reasoning) -> demo ? adapter : Providers.select(route, selected, reasoning));
            return new Agent(sessions, adapter, mode, approve, extensions, maxSteps, sandbox, routing, persist);
        }
    }

    @Command(name="headless", description="Run one prompt and exit. Use - for stdin.", mixinStandardHelpOptions=true)
    static final class Headless extends RuntimeOptions implements Callable<Integer> {
        @Option(names = "--json", description = "Write newline-delimited JSON events") boolean json;
        @Option(names = "--session-id", description = "Continue a session in this workspace") String sessionId;
        @Option(names = "--permission-mode", defaultValue = "read-only",
                description = "read-only, workspace-write or danger-full-access") String permissions;
        @Option(names = "--approval-policy", defaultValue = "ask",
                description = "Shell approval: ask (interactive console) or never (deny)") String policy;
        @Option(names = "--shell-sandbox", defaultValue = "off",
                description = "Write isolation for Bash: off, bwrap or landlock:/absolute/path/to/landlock-run")
        String sandbox;
        @Option(names = "--persistent-shell", description = "Retain approved Bash state within one turn")
        boolean persistent;
        @Option(names = "--watch-plugins", description = "Reload changes in --plugin-dir during a turn")
        boolean watchPlugins;
        @Option(names = "--mcp-url", description = "Trust a Streamable HTTP MCP endpoint (HTTPS or loopback)")
        java.net.URI mcpUrl;
        @Option(names = "--plugin-dir", description = "Trust and load tool JARs from this directory") Path pluginDir;
        @Option(names = "--mcp-command", description = "Trust and run a local MCP server (JSON argv array)") String mcp;
        @Option(names = "--lsp-command", description = "Trust and run a local LSP server (JSON argv array)") String lsp;
        @Option(names = "--image", description = "Attach a local project image for this turn (2 MiB maximum)") Path image;
        @Option(names = "--skills-dir", description = "Load trusted local SKILL.md instructions") Path skillsDir;
        @Option(names = "--instructions", description = "Include workspace AGENTS.md as user-provided context")
        boolean instructions;
        @Option(names = "--file-references", description = "Expand explicit @file references within the workspace")
        boolean references;
        @Option(names = "--goals", description = "Expose tools to manage the current session goal") boolean goals;
        @Option(names = "--powershell", description = "Offer interactive PowerShell 7 with per-command approval")
        boolean powershell;
        @Option(names = "--planning", description = "Enable session todo tools") boolean planning;
        @Option(names = "--plan-mode", description = "on or off. When on, restrict this session to planning and reads.")
        String planMode;
        @Option(names = "--delegate", description = "Allow workflow calls to read-only subagents (up to 16)") boolean delegate;
        @Parameters(arity = "0..*", paramLabel = "TASK") String[] words = {};

        private static boolean confirm(String request) {
            var console = System.console();
            if (console == null) return false;
            String safe = request.replaceAll("[\\p{Cntrl}\\p{Cf}]", "?");
            return "yes".equals(console.readLine("Allow shell operation %s? Type yes: ", safe));
        }

        @Override public Integer call() throws Exception {
            if (!Set.of("ask","never").contains(policy)) throw new IllegalArgumentException("Unknown approval policy");
            if (!Set.of("read-only","workspace-write","danger-full-access").contains(permissions))
                throw new IllegalArgumentException("Unknown permission mode");
            if (mcp != null && mcpUrl != null) throw new IllegalArgumentException("Choose --mcp-command or --mcp-url");
            if (watchPlugins && pluginDir == null) throw new IllegalArgumentException("--watch-plugins requires --plugin-dir");
            if (persistent && !permissions.equals("danger-full-access"))
                throw new IllegalArgumentException("--persistent-shell requires --permission-mode danger-full-access");
            boolean interactive = System.console() != null && !json && "ask".equals(policy);
            if (powershell && (!interactive || !permissions.equals("danger-full-access")))
                throw new IllegalArgumentException("--powershell requires danger-full-access and an interactive approval console");
            if (planMode != null && !Set.of("on","off").contains(planMode))
                throw new IllegalArgumentException("Choose --plan-mode on or off");
            new ShellSandbox(sandbox);
            String prompt = String.join(" ", words);
            if (words.length == 0 || prompt.equals("-")) {
                byte[] bytes = System.in.readNBytes(1_000_001);
                if (bytes.length > 1_000_000) throw new IOException("Stdin exceeds 1 MB");
                prompt = new String(bytes, StandardCharsets.UTF_8).stripTrailing();
            }
            if (prompt.isBlank()) throw new IllegalArgumentException("Provide a task or pipe it to stdin");
            image = Attachment.workspacePath(cwd, image);
            cwd = cwd.toRealPath();
            var sessions = new Sessions(home);
            if (sessionId != null) sessions.history(sessionId, cwd);
            if (instructions || references) prompt = ProjectContext.expand(cwd, prompt, instructions, references);
            String id = sessionId == null ? "session-" + UUID.randomUUID() : sessionId;
            var plan = new Planning(home, cwd, id, interactive ? Headless::reviewPlan : null);
            boolean restricted = planMode != null ? planMode.equals("on") : plan.active();
            if (restricted && (!permissions.equals("read-only") || pluginDir != null || mcpUrl != null
                    || mcp != null || lsp != null || skillsDir != null || delegate || goals))
                throw new IllegalArgumentException("Plan mode requires read-only access without external tools or delegation");
            try (var plugins = pluginDir == null ? null : new Plugins(pluginDir);
                 var language = lsp == null ? null : new LspTool(List.of(MAPPER.readValue(lsp, String[].class)),cwd);
                 var peer = mcpUrl != null ? new McpClient(mcpUrl)
                        : mcp == null ? null : new McpClient(List.of(MAPPER.readValue(mcp, String[].class)), cwd)) {
                List<Tool> extras = new ArrayList<>();
                if (powershell) extras.add(new PowerShellTool(cwd, permissions, Headless::confirm, sandbox));
                if (language != null) extras.add(language);
                if (skillsDir != null) extras.add(new Skills(skillsDir));
                if (delegate) extras.add(new Workflow(agent(),cwd,4));
                if (plugins != null) {
                    if (watchPlugins) plugins.watch(e -> System.err.println("Plugin reload: " + e.getMessage()));
                    extras.addAll(watchPlugins ? plugins.liveTools() : plugins.tools());
                }
                if (peer != null) extras.addAll(peer.tools());
                if (sessionId == null) sessions.create(id, cwd);
                if (planMode != null) plan.setActive(restricted);
                if (planning || planMode != null || restricted) extras.addAll(plan.tools());
                if (goals) extras.addAll(new Goals(home, cwd, id).tools());
                Agent agent = agent(sessions, permissions, interactive ? Headless::confirm : null,
                        extras, sandbox, persistent);
                if (json) System.out.println(MAPPER.createObjectNode().put("type", "session")
                        .put("sessionId", id).put("cwd", cwd.toString()));
                String answer;
                try {
                    answer = agent.run(id, cwd, prompt, image, e -> { if (json) emit(e); });
                } catch (Exception failure) {
                    if (json) finish(id, failure instanceof InterruptedException ? "cancelled" : "failed", "");
                    throw failure;
                }
                if (json) finish(id, "completed", answer);
                else System.out.println(answer);
                return 0;
            }
        }

        private static boolean reviewPlan(String text) {
            var console = System.console();
            if (console == null) return false;
            String safe = text.replaceAll("[\\p{Cntrl}\\p{Cf}&&[^\\n]]", "?");
            return "yes".equals(console.readLine("%s%nApprove this plan for the next turn? Type yes: ", safe));
        }

        private static void emit(ObjectNode event) {
            var data = switch (event.path("type").asText()) {
                case "tool_call" -> MAPPER.createObjectNode().put("type","tool_call")
                        .put("callId",event.path("id").asText()).put("tool",event.path("name").asText())
                        .<ObjectNode>set("input",event.get("input"));
                case "tool_result" -> MAPPER.createObjectNode().put("type","tool_result")
                        .put("callId",event.path("id").asText()).put("result",event.path("output").asText())
                        .put("status",event.path("error").asBoolean() ? "error" : "completed");
                default -> event;
            };
            System.out.println(data);
        }

        private static void finish(String id, String kind, String answer) {
            var event = MAPPER.createObjectNode().put("type","final").put("sessionId",id).put("text",answer);
            event.putObject("reason").put("kind",kind);
            System.out.println(event);
        }
    }

    @Command(name="web", description="Serve the local Web client on 127.0.0.1.", mixinStandardHelpOptions=true)
    static final class Web extends RuntimeOptions implements Callable<Integer> {
        @Option(names="--ui", defaultValue="compact", description="compact (embedded) or original (built Node + React)")
        String ui;
        @Option(names="--browse-picker", description="Use the upstream folder browser with --ui original")
        boolean browsePicker;
        @Option(names="--port",defaultValue="3080",description="Local port (0 for automatic selection)") int port;
        @Option(names="--no-open",description="Skip browser launch (default)") boolean noOpen;
        @Option(names="--shutdown-on-stdin-close",description="Stop when the desktop host closes stdin")
        boolean stopOnEof;
        public Integer call() throws Exception {
            if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid port");
            if ("original".equals(ui)) {
                var original = agent(new Sessions(home.resolve("original-agent")), "read-only", null, List.of(), "off", false);
                return OriginalWeb.run(original, cwd.toRealPath(), home.toAbsolutePath(), port, demo, stopOnEof, browsePicker);
            }
            if (!"compact".equals(ui)) throw new IllegalArgumentException("Choose --ui compact or original");
            if (browsePicker) throw new IllegalArgumentException("--browse-picker requires --ui original");
            try (var web = new WebServer(agent(),cwd.toRealPath(),port,demo)) {
                web.start();
                Runtime.getRuntime().addShutdownHook(new Thread(web::close));
                System.out.println(web.launchUrl());
                if (stopOnEof) System.in.transferTo(java.io.OutputStream.nullOutputStream());
                else new CountDownLatch(1).await();
                return 0;
            }
        }
    }

    static class Interactive extends RuntimeOptions {
        @Option(names="--permission-mode", defaultValue="read-only",
                description="read-only or workspace-write (requires one-time approvals from the client)")
        String permissions;
        @Override Agent agent() {
            if (!Set.of("read-only", "workspace-write").contains(permissions))
                throw new IllegalArgumentException("Choose read-only or workspace-write for RPC");
            return agent(permissions, null, List.of(), "off", false);
        }
    }

    @Command(name="sdk", aliases="sdk-minimal", description="Serve SDK JSON-RPC over stdio.", mixinStandardHelpOptions=true)
    static final class Sdk extends Interactive implements Callable<Integer> {
        public Integer call() throws Exception {
            new SdkServer(agent(),cwd.toRealPath()).serve(System.in,System.out);
            return 0;
        }
    }

    @Command(name="acp", description="Serve ACP over stdio.", mixinStandardHelpOptions=true)
    static final class Acp extends Interactive implements Callable<Integer> {
        public Integer call() throws Exception {
            new AcpServer(agent(),cwd.toRealPath()).serve(System.in,System.out);
            return 0;
        }
    }

    @Command(name="jobs",description="Queue and run local read-only tasks.",mixinStandardHelpOptions=true)
    static final class Queue extends RuntimeOptions implements Callable<Integer> {
        @Parameters(index="0",paramLabel="submit|list|cancel|work|worker|status|await|log") String operation;
        @Parameters(index="1",arity="0..1",paramLabel="PROMPT_OR_ID") String argument;
        @Option(names="--at",description="Earliest start, in ISO-8601 UTC, defaults to now") String when;
        @Option(names="--timeout-ms",description="Maximum wait for await (default 30000)") Long timeout;
        @Option(names="--poll-ms",description="Worker polling interval (default 1000)") Long poll;
        public Integer call() throws Exception {
            if (timeout != null && !operation.equals("await")) throw new IllegalArgumentException("--timeout-ms requires await");
            if (poll != null && !operation.equals("worker")) throw new IllegalArgumentException("--poll-ms requires worker");
            if (Set.of("status", "await", "log", "cancel").contains(operation) && argument == null)
                throw new IllegalArgumentException("Missing job id");
            if (argument != null && Set.of("list","work","worker").contains(operation))
                throw new IllegalArgumentException("Unexpected argument for " + operation);
            if (when != null && !operation.equals("submit")) throw new IllegalArgumentException("--at requires submit");
            var jobs = new io.github.zer0drv.dsh.workflow.Jobs(agent(),home,cwd.toRealPath());
            switch (operation) {
                case "submit" -> System.out.println(jobs.submit(Objects.requireNonNull(argument,"Missing prompt"),
                        when == null ? java.time.Instant.now() : java.time.Instant.parse(when)));
                case "list" -> System.out.println(jobs.list());
                case "work" -> System.out.println(jobs.workDue());
                case "worker" -> jobs.workContinuously(poll == null ? 1000 : poll);
                case "status" -> System.out.println(jobs.status(argument));
                case "await" -> System.out.println(jobs.await(argument, timeout == null ? 30_000 : timeout));
                case "log" -> System.out.println(jobs.log(argument));
                case "cancel" -> {
                    if (!jobs.cancel(Objects.requireNonNull(argument,"Missing id")))
                        throw new IllegalArgumentException("No cancellable job with that id");
                }
                default -> throw new IllegalArgumentException("Unknown jobs operation: " + operation);
            }
            return 0;
        }
    }

    @Command(name="workflow",description="Run read-only tasks in ordered phases.",mixinStandardHelpOptions=true)
    static final class Batch extends RuntimeOptions implements Callable<Integer> {
        @Parameters(paramLabel="FILE",description="UTF-8 JSON workflow definition") Path file;
        @Option(names="--parallelism",defaultValue="4",description="Concurrent child sessions (1..8)") int parallelism;
        public Integer call() throws Exception {
            var jobs = new Workflow(agent(),cwd.toRealPath(),parallelism);
            var input = MAPPER.readerFor(ObjectNode.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .<ObjectNode>readValue(file.toFile());
            System.out.println(jobs.execute(Objects.requireNonNull(input,"Missing workflow")));
            return 0;
        }
    }

    @Command(name="goal", description="Read or manage a session goal without calling a model.", mixinStandardHelpOptions=true)
    static final class Goal extends Storage implements Callable<Integer> {
        @Option(names="--session-id", required=true) String sessionId;
        @Parameters(arity="0..*", paramLabel="OBJECTIVE|edit|pause|resume|clear") String[] action = {};

        public Integer call() throws Exception {
            Path root = cwd.toRealPath();
            new Sessions(home).stats(sessionId, root);
            var goals = new Goals(home, root, sessionId);
            System.out.println(action.length == 0 ? goals.get() : goals.command("/goal " + String.join(" ", action)));
            return 0;
        }
    }

    @Command(name="plugin", description="Manage trusted local Java plugins.", mixinStandardHelpOptions=true)
    static final class Plugin implements Callable<Integer> {
        @Option(names="--plugin-dir", required=true, description="Private trusted plugin directory") Path pluginDir;
        @Parameters(index="0",paramLabel="list|install|enable|disable|remove") String operation;
        @Parameters(index="1",arity="0..1",paramLabel="JAR_OR_NAME") String target;

        public Integer call() throws Exception {
            if (operation.equals("list") != (target == null))
                throw new IllegalArgumentException("Expected list, install JAR, enable NAME, disable NAME or remove NAME");
            var plugins = new PluginDirectory(pluginDir);
            switch (operation) {
                case "list" -> System.out.println(MAPPER.writeValueAsString(plugins.list()));
                case "install" -> System.out.println(plugins.install(Path.of(target)));
                case "enable" -> System.out.println(plugins.enable(target));
                case "disable" -> System.out.println(plugins.disable(target));
                case "remove" -> System.out.println(plugins.remove(target));
                default -> throw new IllegalArgumentException("Expected list, install, enable, disable or remove");
            }
            return 0;
        }
    }

    @Command(name="session",description="Manage and replay session transcripts.",mixinStandardHelpOptions=true)
    static final class Transcript extends Storage implements Callable<Integer> {
        @Parameters(index="0",paramLabel="list|archived|archive|restore|import|export|export-original|events|replay|search|stats")
        String operation;
        @Parameters(index="1",arity="0..1",paramLabel="FILE") Path file;
        @Option(names="--session-id",description="Session in this workspace") String sessionId;
        @Option(names="--after",description="Exclusive event sequence for events (default -1)") Long after;
        @Option(names="--limit",description="1..1000 results (events 100, search 20 by default)") Integer limit;
        @Option(names="--query",description="Text to find in user/assistant messages") String query;
        public Integer call() throws Exception {
            if (!operation.equals("events") && after != null)
                throw new IllegalArgumentException("--after requires events");
            if (!Set.of("events","search").contains(operation) && limit != null)
                throw new IllegalArgumentException("--limit requires events or search");
            if (operation.equals("search") != (query != null))
                throw new IllegalArgumentException("Use --query with search only");
            if (Set.of("import", "export", "export-original").contains(operation) != (file != null))
                throw new IllegalArgumentException("FILE is required only for import, export or export-original");
            if (!Set.of("list", "archived", "import", "search").contains(operation) && sessionId == null)
                throw new IllegalArgumentException("Missing --session-id");
            var storage = new Sessions(home);
            switch (operation) {
                case "list" -> System.out.println(storage.list(cwd));
                case "stats" -> System.out.println(storage.stats(sessionId, cwd));
                case "search" -> System.out.println(storage.search(cwd, query, limit == null ? 20 : limit));
                case "archived" -> System.out.println(storage.archived(cwd));
                case "archive" -> storage.archive(sessionId, cwd);
                case "restore" -> storage.restore(sessionId, cwd);
                case "events" -> System.out.println(storage.events(sessionId, cwd,
                        after == null ? -1L : after, limit == null ? 100 : limit));
                case "replay" -> System.out.println(storage.replay(sessionId, cwd));
                case "import" -> System.out.println(storage.importLog(file,cwd));
                case "export" -> storage.exportLog(sessionId, cwd, file);
                case "export-original" -> storage.exportOriginal(sessionId, cwd, file);
                default -> throw new IllegalArgumentException("Unknown session operation: " + operation);
            }
            return 0;
        }
    }
}
