package io.github.zer0drv.dsh.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;

import java.nio.file.Path;
import java.util.*;

/** DSH SDK JSON-RPC over standard input/output. Sessions run independently and serialize their own turns. */
public final class SdkServer extends JsonRpcEndpoint {
    private final Map<String, Session> sessions = new HashMap<>();

    public SdkServer(Harness harness, Path cwd) {
        super(harness, cwd);
    }

    @Override
    protected ObjectNode initialize(JsonNode params) throws Exception {
        requireWorkspace(params);
        return object("serverInfo", object("name", "deepseek-harness-sdk-runtime", "version", "0.1.0"));
    }

    @Override
    protected void handle(JsonNode id, String method, JsonNode params) throws Exception {
        switch (method) {
            case "session/prompt", "session/query" -> {
                String text = textInput(params.path("contentBlocks"));
                String sessionId = required(params, "sessionId");
                var session = open(sessionId);
                session.enqueue(id, new Prompt(UUID.randomUUID().toString(), text), method.equals("session/query"));
            }
            case "session/resume" -> {
                String sessionId = required(params, "sessionId");
                if (sessions.containsKey(sessionId)) throw new IllegalArgumentException("Session already open");
                var resumed = new Session(sessionId, sessionId);
                for (var message : harness.history(sessionId, cwd)) {
                    if (message.path("role").asText().equals("user") &&
                            !message.at("/content/0/type").asText().equals("tool_result")) resumed.turn++;
                }
                sessions.put(sessionId, resumed);
                reply(id, object());
            }
            case "session/wait" -> {
                var session = sessions.get(required(params, "sessionId"));
                if (session == null) throw new IllegalArgumentException("Unknown session");
                session.waitUntilIdle(id);
            }
            case "session/working-directory/get", "session/working-directory/set" -> {
                if (method.endsWith("/set")) {
                    Path requested = cwd.resolve(required(params, "path"));
                    requireWorkspace(object("cwd", requested.toString()));
                }
                open(required(params, "sessionId"));
                reply(id, object("cwd", cwd.toString()));
            }
            default -> error(id, -32601, "Method not found");
        }
    }

    private Session open(String id) throws Exception {
        var session = sessions.get(id);
        if (session == null) {
            session = new Session(id, harness.create(id, cwd));
            sessions.put(id, session);
        }
        return session;
    }

    private record Prompt(String id, String text) {}

    private final class Session {
        private final String externalId;
        private final String localId;
        private final Queue<Prompt> pending = new ArrayDeque<>();
        private final List<JsonNode> waiters = new ArrayList<>();
        private int turn;
        private int step;
        private boolean running;
        private boolean failed;

        Session(String externalId, String localId) {
            this.externalId = externalId;
            this.localId = localId;
        }

        synchronized void enqueue(JsonNode id, Prompt prompt, boolean query) {
            if (pending.size() >= 64) throw new IllegalArgumentException("Session queue full");
            pending.add(prompt);
            var receipt = object("messageId", prompt.id());
            if (query) receipt.put("kind", "prompt");
            reply(id, receipt);
            if (!running) {
                running = true;
                workers.execute(this::drain);
            }
        }

        synchronized void waitUntilIdle(JsonNode id) {
            if (running) waiters.add(id);
            else if (failed) error(id, -32603, "Session failed");
            else reply(id, object());
        }

        private void drain() {
            while (true) {
                Prompt prompt;
                synchronized (this) {
                    if (Thread.currentThread().isInterrupted()) pending.clear();
                    prompt = pending.poll();
                    if (prompt == null) {
                        running = false;
                        status("idle");
                        waiters.forEach(this::waitUntilIdle);
                        waiters.clear();
                        return;
                    }
                }
                runTurn(prompt);
            }
        }

        private void runTurn(Prompt prompt) {
            turn++;
            step = 0;
            var user = object("role", "user", "source", object("kind", "user"),
                    "id", prompt.id(), "content", List.of(textBlock(prompt.text())));
            event("agent/inbox/spliced", object("target", "next-turn", "start", 0, "inserted", List.of(user)));
            status("running");
            event("turn/start", object("turn", turn));
            event("agent/inbox/spliced", object("target", "next-turn", "start", 0,
                    "removedCount", 1, "inserted", List.of()));
            event("user/message", user);
            ObjectNode reason;
            try {
                String answer = harness.run(localId, cwd, prompt.text(), this::stream);
                if (step == 0) startStep(1);
                var message = object("id", UUID.randomUUID().toString(), "role", "assistant",
                        "content", List.of(textBlock(answer)));
                event("assistant/message", object("turn", turn, "step", step, "message", message));
                event("step/end", object("turn", turn, "step", step));
                reason = object("kind", "completed");
                failed = false;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                reason = object("kind", "aborted", "reason", object("kind", "disposed"));
                failed = true;
            } catch (Exception failure) {
                reason = object("kind", "error", "error", object("code", "UNKNOWN", "message", "Agent execution failed"));
                failed = true;
            }
            event("turn/end", object("turn", turn, "reason", reason));
        }

        private void startStep(int next) {
            if (step != 0) event("step/end", object("turn", turn, "step", step));
            step = next;
            event("step/start", object("turn", turn, "step", step));
        }

        private void stream(ObjectNode update) {
            String type = update.path("type").asText();
            if (step == 0 && !type.equals("step_start") && !type.equals("turn_start")) startStep(1);
            switch (type) {
                case "step_start" -> startStep(update.path("step").asInt(step + 1));
                case "text" -> event("assistant/chunk", object("turn", turn, "step", step, "chunk",
                        object("type", "text-delta", "index", 0, "text", update.path("text"))));
                case "tool_call" -> event("tool/call", object("turn", turn, "step", step, "callId", update.path("id"),
                        "name", update.path("name"), "arguments", update.path("input").toString()));
                case "tool_result" -> event("tool/result", object("turn", turn, "step", step, "message",
                        object("role", "tool", "toolCallId", update.path("id"),
                                "isError", update.path("error").asBoolean(),
                                "content", List.of(textBlock(update.path("output").asText())))));
            }
        }

        private void event(String type, ObjectNode data) {
            notification("session.event", object("sessionId", externalId, "event", object("type", type, "data", data)));
        }

        private void status(String status) {
            notification("session.status", object("sessionId", externalId, "status", status));
        }
    }
}
