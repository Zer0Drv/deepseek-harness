package io.github.zer0drv.dsh.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** DSH SDK JSON-RPC over standard input/output. Sessions run independently and serialize their own turns. */
public final class SdkServer extends JsonRpcEndpoint {
    private final Map<String, Session> sessions = new HashMap<>();
    private boolean approvals;
    private boolean questions;
    private String model;
    private String effort;
    private Integer maxTokens;

    public SdkServer(Harness harness, Path cwd) {
        super(harness, cwd);
    }

    @Override
    protected ObjectNode initialize(JsonNode params) throws Exception {
        requireWorkspace(params);
        if (params.has("provider") && !required(params, "provider").equals("deepseek-official")) {
            throw new IllegalArgumentException("Unsupported provider for this SDK launch");
        }
        var maximum = params.path("maxTokens");
        if (params.has("maxTokens") && (!maximum.isIntegralNumber()
                || !maximum.canConvertToInt() || maximum.intValue() <= 0)) {
            throw new IllegalArgumentException("maxTokens must be a positive integer");
        }
        maxTokens = params.has("maxTokens") ? maximum.intValue() : null;
        if (params.has("approvalRequests") && !params.get("approvalRequests").isBoolean()) {
            throw new IllegalArgumentException("approvalRequests must be boolean");
        }
        var capabilities = params.path("capabilities");
        if (params.has("capabilities") && (!capabilities.isObject()
                || capabilities.has("userQuestions") && !capabilities.get("userQuestions").isBoolean())) {
            throw new IllegalArgumentException("capabilities.userQuestions must be boolean");
        }
        approvals = params.path("approvalRequests").asBoolean();
        questions = capabilities.path("userQuestions").asBoolean();
        model = params.has("model") ? required(params, "model") : harness.model();
        effort = params.has("reasoningEffort") ? required(params, "reasoningEffort") : harness.effort();
        if (!harness.models().contains(model)) {
            // Both published clients send this route even for a fixed, offline runtime.
            if (harness.models().size() == 1 && model.equals("deepseek-v4-flash")) model = harness.model();
            else throw new IllegalArgumentException("Unsupported model");
        }
        if (!Set.of("off", "low", "high", "max").contains(effort)) {
            throw new IllegalArgumentException("Unsupported reasoningEffort");
        }
        return object("serverInfo", object("name", "deepseek-harness-sdk-runtime", "version", "0.2.0-SNAPSHOT"));
    }

    @Override
    protected boolean isNotification(String method) {
        return method.equals("session/cancel");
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
            case "session/cancel" -> {
                var session = sessions.get(required(params, "sessionId"));
                if (session != null) session.cancel();
                reply(id, object());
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

    private static ObjectNode validatedAnswers(ArrayNode questions, JsonNode response) {
        var byId = new HashMap<String, JsonNode>();
        for (var question : questions) {
            if (byId.put(required(question, "id"), question) != null) {
                throw new IllegalArgumentException("Duplicate question id");
            }
        }
        var answers = response.path("answers");
        if (response.has("cancelled") || !answers.isArray() || answers.size() != questions.size()) {
            throw new IllegalArgumentException("Expected an answer for each question");
        }
        var result = object();
        var accepted = result.putArray("answers");
        for (var answer : answers) {
            var id = required(answer, "id");
            var question = byId.remove(id);
            if (question == null) throw new IllegalArgumentException("Unexpected answer id");
            var labels = new HashSet<String>();
            for (var option : question.path("options")) labels.add(required(option, "label"));
            var selected = answer.path("selected");
            if (!selected.isArray()) throw new IllegalArgumentException("Expected an array of selected labels");
            for (var label : selected) {
                if (!labels.remove(label.textValue())) throw new IllegalArgumentException("Unexpected answer label");
            }
            int count = selected.size() + (answer.hasNonNull("custom") ? 1 : 0);
            if (count == 0 || (count > 1 && !question.path("multiSelect").asBoolean())) {
                throw new IllegalArgumentException("Invalid selection count");
            }
            var item = object("id", id, "selected", selected);
            if (answer.hasNonNull("custom")) item.put("custom", required(answer, "custom"));
            accepted.add(item);
        }
        return result;
    }

    private final class Session {
        private final String externalId;
        private final String localId;
        private final Queue<Prompt> pending = new ArrayDeque<>();
        private final List<JsonNode> waiters = new ArrayList<>();
        private int turn;
        private int step;
        private boolean running;
        private boolean failed;
        private Thread worker;
        private volatile boolean cancelled;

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

        synchronized void cancel() {
            if (!running) return;
            cancelled = true;
            if (worker != null) worker.interrupt();
        }

        private void drain() {
            while (true) {
                Prompt prompt;
                synchronized (this) {
                    prompt = pending.poll();
                    if (prompt == null) {
                        running = false;
                        status("idle");
                        waiters.forEach(this::waitUntilIdle);
                        waiters.clear();
                        return;
                    }
                    worker = Thread.currentThread();
                }
                runTurn(prompt);
                synchronized (this) {
                    worker = null;
                    cancelled = false;
                    if (Thread.interrupted() && workers.isShutdown()) pending.clear();
                }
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
                if (cancelled) throw new InterruptedException();
                var options = new Harness.TurnOptions(model, effort, maxTokens,
                        approvals ? this::approve : null, questions ? this::ask : null);
                String answer = harness.run(localId, cwd, prompt.text(), this::stream, options);
                if (step == 0) startStep(1);
                var message = object("id", UUID.randomUUID().toString(), "role", "assistant",
                        "content", List.of(textBlock(answer)));
                event("assistant/message", object("turn", turn, "step", step, "message", message));
                event("step/end", object("turn", turn, "step", step));
                reason = object("kind", "completed");
                failed = false;
            } catch (InterruptedException interrupted) {
                reason = object("kind", "aborted", "reason", object("kind", cancelled ? "user" : "disposed"));
                failed = true;
            } catch (Exception failure) {
                reason = cancelled ? object("kind", "aborted", "reason", object("kind", "user"))
                        : object("kind", "error", "error", object("code", "UNKNOWN", "message", "Agent execution failed"));
                failed = true;
            }
            event("turn/end", object("turn", turn, "reason", reason));
        }

        private boolean approve(String toolName, String callId, String reason) throws InterruptedException {
            var params = object("sessionId", externalId, "toolName", toolName);
            if (callId != null) params.put("callId", callId);
            if (reason != null) params.put("reason", reason);
            try {
                var answer = request("approval/request", params);
                return !cancelled && "allowed-once".equals(answer.path("outcome").textValue());
            } catch (IOException e) {
                return false;
            }
        }

        private ObjectNode ask(ArrayNode items) throws Exception {
            var requestId = UUID.randomUUID().toString();
            var params = object("sessionId", externalId, "requestId", requestId, "questions", items);
            try {
                var response = request("user-question/ask", params);
                if (response.path("cancelled").isBoolean() && response.get("cancelled").booleanValue()) {
                    return object("cancelled", true);
                }
                return validatedAnswers(items, response);
            } catch (InterruptedException cancelled) {
                notification("user-question.cancelled", object("requestId", requestId, "sessionId", externalId));
                throw cancelled;
            }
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
