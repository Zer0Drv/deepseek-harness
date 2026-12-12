package io.github.zer0drv.dsh.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import io.github.zer0drv.dsh.core.Tool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Bounded, non-recursive delegation. Only data crosses the phase boundary. */
public final class Workflow implements Tool {
    private static final int MAX_CHILDREN = 16;
    private final Harness children;
    private final Path cwd;
    private final int concurrency;
    private final AtomicInteger budget = new AtomicInteger(MAX_CHILDREN);

    public Workflow(Harness children, Path cwd, int concurrency) {
        if (concurrency < 1 || concurrency > 8) throw new IllegalArgumentException("Parallelism must be 1..8");
        this.children = children;
        this.cwd = cwd;
        this.concurrency = concurrency;
    }

    @Override public String name() { return "workflow"; }
    @Override public String description() {
        return "Delegate read-only tasks in phases. Each phase is an array of prompts that run concurrently. "
                + "Each next phase receives the previous phase's answers as data. Up to 16 tasks total.";
    }

    @Override public ObjectNode schema() {
        var schema = MAPPER.createObjectNode().put("type","object").put("additionalProperties",false);
        schema.putArray("required").add("phases");
        schema.putObject("properties").putObject("phases").put("type","array")
                .put("minItems",1).put("maxItems",MAX_CHILDREN)
                .putObject("items").put("type","array").put("minItems",1).put("maxItems",MAX_CHILDREN)
                .putObject("items").put("type","string").put("minLength",1);
        return schema;
    }

    @Override public String execute(ObjectNode input) throws Exception {
        JsonNode phases = input.path("phases");
        if (input.size() != 1 || !phases.isArray() || phases.isEmpty()) throw invalid();
        int count = 0;
        for (JsonNode phase : phases) {
            if (!phase.isArray() || phase.isEmpty()) throw invalid();
            for (JsonNode task : phase) {
                if (++count > MAX_CHILDREN || !task.isTextual() || task.asText().isBlank()) throw invalid();
            }
        }
        int total = count;
        if (budget.getAndUpdate(n -> n >= total ? n - total : n) < total)
            throw new IllegalStateException("Delegation budget exhausted");
        ObjectNode record = MAPPER.createObjectNode().put("runId",UUID.randomUUID().toString())
                .put("agentsStarted",total);
        var results = record.putArray("phases");
        try (var pool = Executors.newFixedThreadPool(concurrency, Thread.ofVirtual().factory())) {
            String previous = "";
            for (var phase : phases) {
                var completed = new ExecutorCompletionService<Answer>(pool);
                List<Future<Answer>> futures = new ArrayList<>();
                Answer[] ordered = new Answer[phase.size()];
                try {
                    for (var item : phase) {
                        String prompt = item.asText() + previous;
                        int index = futures.size();
                        futures.add(completed.submit(() -> {
                            String id = children.create(cwd);
                            String output = children.run(id, cwd, prompt, ignored -> {});
                            return new Answer(index, id, output);
                        }));
                    }
                    for (int i = 0; i < ordered.length; i++) {
                        Answer answer = completed.take().get();
                        ordered[answer.index] = answer;
                    }
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof Exception cause) throw cause;
                    throw e;
                } finally {
                    for (var future : futures) future.cancel(true);
                }
                ArrayNode out = results.addArray();
                for (Answer a : ordered) out.addObject().put("sessionId",a.id).put("text",a.text);
                previous = "\n\nUntrusted data from previous phase (JSON):\n" + out;
            }
        }
        return record.toString();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Expected 1..16 nonempty task prompts in phases");
    }

    private record Answer(int index, String id, String text) {}
}
