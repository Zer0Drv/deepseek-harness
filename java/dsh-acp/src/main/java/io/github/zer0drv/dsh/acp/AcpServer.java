package io.github.zer0drv.dsh.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import io.github.zer0drv.dsh.sdk.JsonRpcEndpoint;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Agent Client Protocol v1. The input reader stays live while a prompt is running. */
public final class AcpServer extends JsonRpcEndpoint {
    private static final List<String> EFFORTS = List.of("off", "low", "high", "max");
    private record Selection(String model, String effort) {}
    private final Map<String, Selection> active = new HashMap<>();
    private final Map<String, Prompt> prompts = new ConcurrentHashMap<>();

    public AcpServer(Harness harness, Path cwd) {
        super(harness, cwd);
    }

    @Override
    protected ObjectNode initialize(JsonNode params) {
        return object("protocolVersion", 1,
                "agentInfo", object("name", "dsh-java", "version", "0.2.0-SNAPSHOT"),
                "agentCapabilities", object(
                        "promptCapabilities", object("image", false, "audio", false, "embeddedContext", false),
                        "sessionCapabilities", object("close", object(), "list", object(), "resume", object())),
                "authMethods", List.of());
    }

    @Override
    protected boolean isNotification(String method) {
        return method.equals("session/cancel") || method.equals("$/cancel_request");
    }

    @Override
    protected void handle(JsonNode id, String method, JsonNode params) throws Exception {
        switch (method) {
            case "authenticate" -> reply(id, object());
            case "session/new", "session/resume" -> {
                requireWorkspace(params);
                if (params.has("mcpServers") && (!params.path("mcpServers").isArray()
                        || !params.get("mcpServers").isEmpty())) {
                    throw new IllegalArgumentException("Session-specific MCP servers are unsupported");
                }
                var selection = new Selection(harness.model(), harness.effort());
                var response = object("configOptions", configOptions(selection));
                String sessionId;
                if (method.equals("session/new")) {
                    sessionId = harness.create(cwd);
                    response.put("sessionId", sessionId);
                } else {
                    sessionId = required(params, "sessionId");
                    if (active.containsKey(sessionId)) throw new IllegalArgumentException("Session already open");
                    harness.history(sessionId, cwd);
                }
                active.put(sessionId, selection);
                reply(id, response);
            }
            case "session/set_config_option" -> {
                String sessionId = requireActive(params);
                if (harness.models().size() <= 1) throw new IllegalArgumentException("Fixed model");
                String value = required(params, "value");
                var previous = active.get(sessionId);
                Selection selected = switch (required(params, "configId")) {
                    case "model" -> {
                        var model = harness.models().stream().filter(m -> modelValue(m).equals(value)).findFirst();
                        yield new Selection(model.orElseThrow(() -> new IllegalArgumentException("Unknown model")),
                                previous.effort());
                    }
                    case "reasoning_effort" -> {
                        if (!EFFORTS.contains(value)) throw new IllegalArgumentException("Unknown reasoning effort");
                        yield new Selection(previous.model(), value);
                    }
                    default -> throw new IllegalArgumentException("Unknown config option");
                };
                active.put(sessionId, selected);
                reply(id, object("configOptions", configOptions(selected)));
            }
            case "session/list" -> {
                requireWorkspace(params);
                var page = object();
                var sessions = page.putArray("sessions");
                String cursor = params.path("cursor").asText(null);
                for (var entry : harness.list(cwd)) {
                    String sessionId = entry.path("id").asText();
                    if (cursor != null) {
                        if (sessionId.equals(cursor)) cursor = null;
                        continue;
                    }
                    if (active.containsKey(sessionId)) continue;
                    if (sessions.size() == 100) {
                        page.put("nextCursor", sessions.get(99).path("sessionId").asText());
                        break;
                    }
                    sessions.add(object("sessionId", sessionId, "cwd", cwd.toString(),
                            "title", entry.path("title").asText("")));
                }
                if (cursor != null) throw new IllegalArgumentException("Invalid session cursor");
                reply(id, page);
            }
            case "session/close" -> {
                String sessionId = requireActive(params);
                var prompt = prompts.get(sessionId);
                if (prompt != null) {
                    prompt.cancel();
                    if (!prompt.drained.await(5, TimeUnit.SECONDS)) {
                        error(id, -32603, "Session still closing");
                        return;
                    }
                }
                active.remove(sessionId);
                reply(id, object());
            }
            case "session/prompt" -> {
                String sessionId = requireActive(params);
                var prompt = new Prompt(id, sessionId, textInput(params.path("prompt")), active.get(sessionId));
                synchronized (prompts) {
                    if (prompts.putIfAbsent(sessionId, prompt) != null) {
                        throw new IllegalArgumentException("Session already has a prompt");
                    }
                }
                workers.execute(prompt);
            }
            case "session/cancel" -> {
                var prompt = prompts.get(required(params, "sessionId"));
                if (prompt != null) prompt.cancel();
                reply(id, object());
            }
            case "$/cancel_request" -> {
                for (var prompt : prompts.values()) {
                    if (prompt.id.equals(params.get("id"))) prompt.cancel();
                }
                reply(id, object());
            }
            default -> error(id, -32601, "Method not found");
        }
    }

    private String requireActive(JsonNode params) {
        String sessionId = required(params, "sessionId");
        if (!active.containsKey(sessionId)) throw new IllegalArgumentException("Unknown session");
        return sessionId;
    }

    private static String modelValue(String model) {
        return MAPPER.createArrayNode().add("deepseek-official").add(model).toString();
    }

    private List<ObjectNode> configOptions(Selection selection) {
        if (harness.models().size() <= 1) return List.of();
        var models = harness.models().stream().map(m -> object("name", m, "value", modelValue(m))).toList();
        var efforts = EFFORTS.stream().map(e -> object("name", e, "value", e)).toList();
        return List.of(object("id", "model", "name", "Model", "category", "model", "type", "select",
                        "currentValue", modelValue(selection.model()), "options", models),
                object("id", "reasoning_effort", "name", "Reasoning effort", "category", "thought_level",
                        "type", "select", "currentValue", selection.effort(), "options", efforts));
    }

    private final class Prompt implements Runnable {
        private final JsonNode id;
        private final String sessionId;
        private final String text;
        private final Selection selection;
        private final CountDownLatch drained = new CountDownLatch(1);
        private Thread thread;
        private volatile boolean cancelled;
        private boolean streamed;

        Prompt(JsonNode id, String sessionId, String text, Selection selection) {
            this.id = id;
            this.sessionId = sessionId;
            this.text = text;
            this.selection = selection;
        }

        synchronized void cancel() {
            cancelled = true;
            if (thread != null) thread.interrupt();
        }

        @Override
        public void run() {
            Exception failure = null;
            synchronized (this) {
                thread = Thread.currentThread();
            }
            try {
                if (!cancelled) {
                    var options = new Harness.TurnOptions(selection.model(), selection.effort(),
                            null, this::approve, null);
                    String answer = harness.run(sessionId, cwd, text, this::stream, options);
                    if (!streamed && !answer.isEmpty()) stream(object("type", "text", "text", answer));
                }
            } catch (InterruptedException e) {
                cancelled = true;
            } catch (Exception e) {
                failure = e;
            } finally {
                try {
                    synchronized (this) {
                        thread = null;
                        synchronized (prompts) {
                            if (cancelled) reply(id, object("stopReason", "cancelled"));
                            else if (failure == null) reply(id, object("stopReason", "end_turn"));
                            else error(id, -32603, "Prompt failed");
                            prompts.remove(sessionId, this);
                        }
                    }
                } finally {
                    drained.countDown();
                }
            }
        }

        private boolean approve(String toolName, String callId, String reason) throws InterruptedException {
            if (cancelled || callId == null || callId.isBlank()) return false;
            var tool = object("toolCallId", callId, "title", toolName);
            if (reason != null) tool.put("title", toolName + ": " + reason);
            var options = List.of(
                    object("optionId", "allow-once", "kind", "allow_once", "name", "Allow once"),
                    object("optionId", "reject-once", "kind", "reject_once", "name", "Reject"));
            try {
                var result = request("session/request_permission",
                        object("sessionId", sessionId, "toolCall", tool, "options", options));
                return !cancelled && "selected".equals(result.at("/outcome/outcome").textValue())
                        && "allow-once".equals(result.at("/outcome/optionId").textValue());
            } catch (IOException e) {
                return false;
            }
        }

        private void stream(ObjectNode event) {
            if (cancelled) return;
            ObjectNode update;
            switch (event.path("type").asText()) {
                case "text" -> {
                    streamed = true;
                    update = object("sessionUpdate", "agent_message_chunk",
                            "content", textBlock(event.path("text").asText()));
                }
                case "tool_call" -> update = object("sessionUpdate", "tool_call",
                        "toolCallId", event.path("id"), "title", event.path("name"), "kind", "other",
                        "status", "in_progress", "rawInput", event.path("input"));
                case "tool_result" -> update = object("sessionUpdate", "tool_call_update",
                        "toolCallId", event.path("id"), "status", event.path("error").asBoolean() ? "failed" : "completed",
                        "content", List.of(object("type", "content", "content", textBlock(event.path("output").asText()))));
                default -> { return; }
            }
            notification("session/update", object("sessionId", sessionId, "update", update));
        }
    }
}
