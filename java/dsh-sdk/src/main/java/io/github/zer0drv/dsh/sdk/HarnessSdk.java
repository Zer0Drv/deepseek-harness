package io.github.zer0drv.dsh.sdk;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * In-process Java client. The application owns the configured runtime.
 * Closing the client interrupts outstanding asynchronous prompts.
 */
public final class HarnessSdk implements AutoCloseable {
    private final Harness runtime;
    private final Path workspace;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public HarnessSdk(Harness runtime, Path workspace) {
        this.runtime = Objects.requireNonNull(runtime);
        this.workspace = workspace.toAbsolutePath().normalize();
    }

    public Session create() throws Exception {
        return new Session(runtime.create(workspace));
    }

    public Session resume(String id) throws Exception {
        runtime.history(id, workspace);
        return new Session(id);
    }

    public ArrayNode list() throws Exception {
        return runtime.list(workspace);
    }

    public final class Session {
        private final String id;

        private Session(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        public ArrayNode history() throws Exception {
            return runtime.history(id, workspace);
        }

        public String run(String prompt) throws Exception {
            return run(prompt, event -> {});
        }

        public String run(String prompt, Consumer<ObjectNode> events) throws Exception {
            return runtime.run(id, workspace, prompt, Objects.requireNonNull(events));
        }

        /** Configure model and optional host callbacks for this turn only. */
        public String run(String prompt, Consumer<ObjectNode> events, Harness.TurnOptions options) throws Exception {
            return runtime.run(id, workspace, prompt, Objects.requireNonNull(events), Objects.requireNonNull(options));
        }

        /** Cancel with Future.cancel(true) to interrupt this turn only. */
        public Future<String> runAsync(String prompt, Consumer<ObjectNode> events) {
            return executor.submit(() -> run(prompt, events));
        }

        public Future<String> runAsync(String prompt, Consumer<ObjectNode> events, Harness.TurnOptions options) {
            return executor.submit(() -> run(prompt, events, options));
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
