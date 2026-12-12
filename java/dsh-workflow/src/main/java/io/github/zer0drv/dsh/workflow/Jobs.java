package io.github.zer0drv.dsh.workflow;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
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

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** A bounded, manually drained job queue per workspace. Never replays a started request. */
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

    private record Job(String id, String status, String prompt, String when, String sessionId, String result) {
        Job update(String next, String session, String summary) {
            return new Job(id, next, prompt, when, session, summary);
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
        var job = new Job(id, "queued", prompt, Objects.requireNonNull(when).toString(), null, null);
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
        return locked(jobs -> MAPPER.valueToTree(jobs));
    }

    public boolean cancel(String id) throws IOException {
        return transition(id, "queued", "cancelled", null, null);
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
                if (jobs.stream().anyMatch(j -> "running".equals(j.status()))) {
                    jobs.replaceAll(j -> "running".equals(j.status())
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
            transition(job.id(), "running", "running", session, null);
            answer = harness.run(session, cwd, job.prompt(), event -> {});
        } catch (InterruptedException e) {
            // FileChannel.lock is interruptible. Leave recovery to the next worker if still interrupted.
            if (!Thread.currentThread().isInterrupted()) {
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

    private boolean transition(String id, String expected, String next, String session, String summary)
            throws IOException {
        return locked(jobs -> {
            for (int i = 0; i < jobs.size(); i++) {
                Job job = jobs.get(i);
                if (job.id().equals(id) && job.status().equals(expected)) {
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
                        || "running".equals(job.status()))) throw new IOException("Invalid job entry");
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
