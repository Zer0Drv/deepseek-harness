package io.github.zer0drv.dsh.cli;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.acp.AcpServer;
import io.github.zer0drv.dsh.agent.Agent;
import io.github.zer0drv.dsh.agent.DemoModel;
import io.github.zer0drv.dsh.core.Model;
import io.github.zer0drv.dsh.core.Tool;
import io.github.zer0drv.dsh.llm.DeepSeek;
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

@Command(name = "dsh", version = "DSH Java 0.1.0", mixinStandardHelpOptions = true,
        description = "Local coding assistant for Java 21. Use --demo to run without network access.",
        subcommands = {Main.Headless.class, Main.Web.class, Main.Sdk.class, Main.Acp.class,
                Main.Transcript.class, Main.Batch.class, Main.Queue.class})
public final class Main implements Runnable {
    @Spec CommandLine.Model.CommandSpec spec;
    public void run() { spec.commandLine().usage(System.out); }

    public static void main(String[] args) {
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
        @Option(names = "--model", description = "Messages model (default deepseek-flash)")
        String model = System.getenv("DEEPSEEK_MODEL");
        @Option(names = "--effort", defaultValue = "high", description = "Reasoning effort: off, low, high, max")
        String effort;
        @Option(names = "--max-steps", defaultValue = "24", description = "Maximum model requests per turn")
        int maxSteps;

        Agent agent() { return agent("read-only", null, List.of()); }
        Agent agent(String mode, Predicate<String> approve, List<Tool> extensions) {
            Model adapter = demo ? new DemoModel() : new DeepSeek(System.getenv("DEEPSEEK_BASE_URL"),
                    System.getenv("DEEPSEEK_API_KEY"), model, effort);
            return new Agent(new Sessions(home), adapter, mode, approve, extensions, maxSteps);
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
        @Option(names = "--plugin-dir", description = "Trust and load tool JARs from this directory") Path pluginDir;
        @Option(names = "--mcp-command", description = "Trust and run a local MCP server (JSON argv array)") String mcp;
        @Option(names = "--lsp-command", description = "Trust and run a local LSP server (JSON argv array)") String lsp;
        @Option(names = "--image", description = "Attach a local project image for this turn (2 MiB maximum)") Path image;
        @Option(names = "--skills-dir", description = "Load trusted local SKILL.md instructions") Path skillsDir;
        @Option(names = "--delegate", description = "Allow workflow calls to read-only subagents (up to 16)") boolean delegate;
        @Parameters(arity = "0..*", paramLabel = "TASK") String[] words = {};

        private static boolean confirm(String request) {
            var console = System.console();
            if (console == null) return false;
            String safe = request.replaceAll("[\\p{Cntrl}\\p{Cf}]", "?");
            return "yes".equals(console.readLine("Allow unsandboxed shell operation %s? Type yes: ", safe));
        }

        @Override public Integer call() throws Exception {
            if (!Set.of("ask","never").contains(policy)) throw new IllegalArgumentException("Unknown approval policy");
            if (!Set.of("read-only","workspace-write","danger-full-access").contains(permissions))
                throw new IllegalArgumentException("Unknown permission mode");
            String prompt = String.join(" ", words);
            if (words.length == 0 || prompt.equals("-")) {
                byte[] bytes = System.in.readNBytes(1_000_001);
                if (bytes.length > 1_000_000) throw new IOException("Stdin exceeds 1 MB");
                prompt = new String(bytes, StandardCharsets.UTF_8).stripTrailing();
            }
            if (prompt.isBlank()) throw new IllegalArgumentException("Provide a task or pipe it to stdin");
            cwd = cwd.toRealPath();
            try (var plugins = pluginDir == null ? null : new Plugins(pluginDir);
                 var language = lsp == null ? null : new LspTool(List.of(MAPPER.readValue(lsp, String[].class)),cwd);
                 var peer = mcp == null ? null : new McpClient(List.of(MAPPER.readValue(mcp, String[].class)), cwd)) {
                List<Tool> extras = new ArrayList<>();
                if (language != null) extras.add(language);
                if (skillsDir != null) extras.add(new Skills(skillsDir));
                if (delegate) extras.add(new Workflow(agent(),cwd,4));
                if (plugins != null) extras.addAll(plugins.tools());
                if (peer != null) extras.addAll(peer.tools());
                Agent agent = agent(permissions, policy.equals("ask") && System.console() != null && !json
                        ? Headless::confirm : null, extras);
                String id = sessionId == null ? agent.create(cwd) : sessionId;
                if (sessionId != null) agent.history(id, cwd);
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
        @Option(names="--port",defaultValue="3080",description="Local port (0 for automatic selection)") int port;
        @Option(names="--no-open",description="Skip browser launch (default)") boolean noOpen;
        @Option(names="--shutdown-on-stdin-close",description="Stop when the desktop host closes stdin")
        boolean stopOnEof;
        public Integer call() throws Exception {
            if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid port");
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

    @Command(name="sdk", aliases="sdk-minimal", description="Serve SDK JSON-RPC over stdio.", mixinStandardHelpOptions=true)
    static final class Sdk extends RuntimeOptions implements Callable<Integer> {
        public Integer call() throws Exception {
            new SdkServer(agent(),cwd.toRealPath()).serve(System.in,System.out);
            return 0;
        }
    }

    @Command(name="acp", description="Serve ACP over stdio.", mixinStandardHelpOptions=true)
    static final class Acp extends RuntimeOptions implements Callable<Integer> {
        public Integer call() throws Exception {
            new AcpServer(agent(),cwd.toRealPath()).serve(System.in,System.out);
            return 0;
        }
    }

    @Command(name="jobs",description="Queue and run local read-only tasks.",mixinStandardHelpOptions=true)
    static final class Queue extends RuntimeOptions implements Callable<Integer> {
        @Parameters(index="0",paramLabel="submit|list|cancel|work") String operation;
        @Parameters(index="1",arity="0..1",paramLabel="PROMPT_OR_ID") String argument;
        @Option(names="--at",description="Earliest start, in ISO-8601 UTC, defaults to now") String when;
        public Integer call() throws Exception {
            if (when != null && !operation.equals("submit")) throw new IllegalArgumentException("--at requires submit");
            var jobs = new io.github.zer0drv.dsh.workflow.Jobs(agent(),home,cwd.toRealPath());
            switch (operation) {
                case "submit" -> System.out.println(jobs.submit(Objects.requireNonNull(argument,"Missing prompt"),
                        when == null ? java.time.Instant.now() : java.time.Instant.parse(when)));
                case "list" -> System.out.println(jobs.list());
                case "work" -> System.out.println(jobs.workDue());
                case "cancel" -> {
                    if (!jobs.cancel(Objects.requireNonNull(argument,"Missing id")))
                        throw new IllegalArgumentException("No pending job with that id");
                }
                default -> throw new IllegalArgumentException("Expected submit, list, cancel or work");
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

    @Command(name="session",description="List, import or export a transcript.",mixinStandardHelpOptions=true)
    static final class Transcript extends Storage implements Callable<Integer> {
        @Parameters(index="0",paramLabel="list|import|export") String operation;
        @Parameters(index="1",arity="0..1",paramLabel="FILE") Path file;
        @Option(names="--session-id",description="Required for export") String sessionId;
        public Integer call() throws Exception {
            var storage = new Sessions(home);
            switch (operation) {
                case "list" -> System.out.println(storage.list(cwd));
                case "import" -> System.out.println(storage.importLog(Objects.requireNonNull(file,"Missing FILE"),cwd));
                case "export" -> storage.exportLog(Objects.requireNonNull(sessionId,"Missing --session-id"),cwd,
                        Objects.requireNonNull(file,"Missing FILE"));
                default -> throw new IllegalArgumentException("Expected list, import or export");
            }
            return 0;
        }
    }
}
