package io.github.zer0drv.dsh.workflow;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** A bounded, persistent job queue per workspace. Never replays a started request. */
public final class Jobs {
    private static final int CAPACITY = 128;
    private static final int MAX_PROMPT_BYTES = 16 * 1024;
    private static final int MAX_STATE_BYTES = 16 * 1024 * 1024;
    private static final Set<String> TERMINAL = Set.of("completed", "cancelled", "failed", "interrupted");
    private static final Set<Path> WORKERS = ConcurrentHashMap.newKeySet();
    private static final Object MUTEX = new Object();

    private final Harness harness;
    private final Path cwd;
    private final Path directory;
    private final Path state;

    private record Entry(long seq, long time, String status, String sessionId, String result) {}

    private record Job(String id, String status, String prompt, String when, String sessionId, String result,
                       List<Entry> entries) {
        Job {
            // A queue written before transition logging has only the current state.
            entries = entries == null ? List.of(new Entry(0, System.currentTimeMillis(), status, sessionId, result))
                    : List.copyOf(entries);
        }

        Job update(String next, String session, String summary) {
            var history = new ArrayList<>(entries);
            history.add(new Entry(history.size(), System.currentTimeMillis(), next, session, summary));
            return new Job(id, next, prompt, when, session, summary, history);
        }

        boolean active() {
            return "running".equals(status) || "cancelling".equals(status);
        }

        ObjectNode view() {
            ObjectNode view = MAPPER.valueToTree(this);
            view.remove("entries");
            return view;
        }
    }

    private record Queue(String workspace, List<Job> jobs) {}

    public Jobs(Harness harness, Path home, Path cwd) throws IOException {
        this.harness = Objects.requireNonNull(harness);
        this.cwd = cwd.toRealPath();
        if (!Files.isDirectory(this.cwd)) throw new IOException("Workspace must be a directory");
        this.directory = home.toAbsolutePath().normalize().resolve("jobs").resolve(key(this.cwd));
        this.state = directory.resolve("queue.json");
    }

    public String submit(String prompt, Instant when) throws IOException {
        if (prompt == null || prompt.isBlank() || prompt.getBytes(StandardCharsets.UTF_8).length > MAX_PROMPT_BYTES) {
            throw new IllegalArgumentException("Provide a nonblank prompt up to 16384 UTF-8 bytes");
        }
        String id = "job-" + UUID.randomUUID();
        var job = new Job(id, "queued", prompt, Objects.requireNonNull(when).toString(), null, null, null);
        return locked(jobs -> {
            if (jobs.size() == CAPACITY) {
                Job oldest = jobs.stream().filter(j -> TERMINAL.contains(j.status())).findFirst()
                        .orElseThrow(() -> new IOException("Job queue is full"));
                jobs.remove(oldest);
            }
            jobs.add(job);
            save(jobs);
            return id;
        });
    }

    public ArrayNode list() throws IOException {
        return locked(jobs -> {
            var results = MAPPER.createArrayNode();
            jobs.forEach(job -> results.add(job.view()));
            return results;
        });
    }

    private Job find(String id) throws IOException {
        return locked(jobs -> jobs.stream().filter(j -> j.id().equals(id)).findFirst()
                .orElseThrow(() -> new IOException("Unknown job in this workspace")));
    }

    public ObjectNode status(String id) throws IOException {
        return find(id).view();
    }

    /** Durable lifecycle entries. Only the final answer summary is retained, never raw tool output. */
    public ArrayNode log(String id) throws IOException {
        return MAPPER.valueToTree(find(id).entries());
    }

    /** A timeout returns the most recent status without cancelling the job. */
    public ObjectNode await(String id, long timeoutMillis) throws IOException, InterruptedException {
        if (timeoutMillis < 0) throw new IllegalArgumentException("Expected a non-negative timeout");
        long start = System.nanoTime();
        while (true) {
            Job job = find(id);
            long remaining = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (TERMINAL.contains(job.status()) || remaining <= 0) return job.view();
            Thread.sleep(Math.min(remaining, 100));
        }
    }

    public boolean cancel(String id) throws IOException {
        return locked(jobs -> {
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                if (!job.id().equals(id)) continue;
                String next = switch (job.status()) {
                    case "queued" -> "cancelled";
                    case "running" -> "cancelling";
                    default -> null;
                };
                if (next == null) return false;
                jobs.set(i, job.update(next, job.sessionId(), null));
                save(jobs);
                return true;
            }
            return false;
        });
    }

    /** Process due jobs until interrupted. Other workers may claim the lease between batches. */
    public void workContinuously(long pollMillis) throws Exception {
        if (pollMillis < 1) throw new IllegalArgumentException("Expected a positive polling interval");
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            workDue();
            Thread.sleep(pollMillis);
        }
    }

    /** Attempt the jobs due at entry in deadline order. A concurrent worker returns zero. */
    public int workDue() throws Exception {
        Instant cutoff = Instant.now();
        ensureDirectory();
        Path worker = directory.resolve("worker.lock");
        if (!WORKERS.add(worker)) return 0;
        try (var channel = FileChannel.open(worker, CREATE, WRITE, NOFOLLOW_LINKS);
             var lease = channel.tryLock()) {
            if (lease == null) return 0;
            List<Job> due = locked(jobs -> {
                // Owning the worker lease proves that any old running entry was abandoned.
                // It may already have performed side effects. Never automatically run it twice.
                if (jobs.stream().anyMatch(Job::active)) {
                    jobs.replaceAll(j -> j.active()
                            ? j.update("interrupted", j.sessionId(), null) : j);
                    save(jobs);
                }
                return jobs.stream()
                        .filter(j -> "queued".equals(j.status()) && !Instant.parse(j.when()).isAfter(cutoff))
                        .sorted(Comparator.comparing(j -> Instant.parse(j.when())))
                        .toList();
            });
            int attempts = 0;
            for (Job job : due) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (!transition(job.id(), "queued", "running", null, null)) continue;
                attempts++;
                execute(job);
            }
            return attempts;
        } finally {
            WORKERS.remove(worker);
        }
    }

    private void execute(Job job) throws IOException, InterruptedException {
        String session = null;
        String answer;
        try {
            session = harness.create(cwd);
            if (!transition(job.id(), "running", "running", session, null)) {
                transition(job.id(), "cancelling", "cancelled", session, null);
                return;
            }
            answer = invoke(job, session);
        } catch (InterruptedException e) {
            // FileChannel.lock is interruptible. Leave recovery to the next worker if still interrupted.
            if (!Thread.currentThread().isInterrupted()) {
                if (transition(job.id(), "cancelling", "cancelled", session, null)) return;
                transition(job.id(), "running", "interrupted", session, null);
            }
            throw e;
        } catch (Exception e) {
            // Keep provider bodies, environment values and arbitrary exception messages out of the queue.
            transition(job.id(), "running", "failed", session, e.getClass().getSimpleName());
            return;
        }
        String summary = answer.codePointCount(0, answer.length()) <= 512
                ? answer : answer.substring(0, answer.offsetByCodePoints(0, 512)) + "…";
        transition(job.id(), "running", "completed", session, summary);
    }

    private String invoke(Job job, String session) throws Exception {
        var run = new FutureTask<>(() -> harness.run(session, cwd, job.prompt(), event -> {}));
        Thread task = Thread.startVirtualThread(run);
        boolean stopRequested = false;
        try {
            while (true) {
                try {
                    return run.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waiting) {
                    // The shared file, not this JVM's worker map, carries cancellation requests.
                    if (!stopRequested && "cancelling".equals(find(job.id()).status())) {
                        stopRequested = true;
                        task.interrupt();
                    }
                } catch (ExecutionException failure) {
                    if (failure.getCause() instanceof Error error) throw error;
                    if (failure.getCause() instanceof Exception error) throw error;
                    throw new IOException("Job execution failed");
                }
            }
        } finally {
            // Retain the worker lease until the active producer has actually stopped.
            if (task.isAlive()) {
                task.interrupt();
                task.join();
            }
        }
    }

    private boolean transition(String id, String expected, String next, String session, String summary)
            throws IOException {
        return locked(jobs -> {
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                if (!job.id().equals(id)) continue;
                if (job.status().equals(expected) || ("cancelling".equals(job.status()) &&
                        ("completed".equals(next) || "failed".equals(next)))) {
                    jobs.set(i, job.update(next, session, summary));
                    save(jobs);
                    return true;
                }
            }
            return false;
        });
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run(List<Job> jobs) throws IOException;
    }

    private <T> T locked(Operation<T> action) throws IOException {
        // FileLock excludes other processes, while overlapping locks within one JVM would throw.
        synchronized (MUTEX) {
            ensureDirectory();
            try (var channel = FileChannel.open(directory.resolve("state.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                 var lock = channel.lock()) {
                return action.run(load());
            }
        }
    }

    private List<Job> load() throws IOException {
        if (Files.notExists(state, NOFOLLOW_LINKS)) return new ArrayList<>();
        if (!Files.isRegularFile(state, NOFOLLOW_LINKS)) throw new IOException("Invalid job state file");
        try (var in = Files.newInputStream(state, NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_STATE_BYTES + 1);
            if (bytes.length > MAX_STATE_BYTES) throw new IOException("Job state too large");
            Queue queue = MAPPER.readerFor(Queue.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes);
            if (queue == null || !cwd.toString().equals(queue.workspace()) || queue.jobs() == null
                    || queue.jobs().size() > CAPACITY) throw new IOException("Invalid job state");
            Set<String> ids = new HashSet<>();
            for (Job job : queue.jobs()) {
                if (job == null || job.id() == null || !ids.add(job.id()) || job.prompt() == null
                        || job.prompt().isBlank() || job.when() == null || job.status() == null
                        || job.prompt().getBytes(StandardCharsets.UTF_8).length > MAX_PROMPT_BYTES
                        || !(TERMINAL.contains(job.status()) || "queued".equals(job.status())
                        || job.active())) throw new IOException("Invalid job entry");
                Instant.parse(job.when());
            }
            return queue.jobs();
        } catch (java.time.format.DateTimeParseException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IOException("Invalid job queue data");
        }
    }

    private void save(List<Job> jobs) throws IOException {
        byte[] data = MAPPER.writeValueAsBytes(new Queue(cwd.toString(), jobs));
        if (data.length > MAX_STATE_BYTES) throw new IOException("Job state too large");
        Path temp = Files.createTempFile(directory, "queue-", ".tmp");
        try {
            try (var out = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            Files.move(temp, state, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void ensureDirectory() throws IOException {
        Path path = directory.getRoot();
        for (Path name : directory) {
            path = path.resolve(name);
            if (Files.isDirectory(path, NOFOLLOW_LINKS)) continue;
            try {
                Files.createDirectory(path);
            } catch (FileAlreadyExistsException e) {
                if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw new IOException("Unsafe job directory");
            }
        }
    }

    private static String key(Path cwd) {
        try {
            byte[] path = cwd.toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(path));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
