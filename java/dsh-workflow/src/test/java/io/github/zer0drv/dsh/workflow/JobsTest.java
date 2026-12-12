package io.github.zer0drv.dsh.workflow;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Harness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class JobsTest {
    @TempDir Path tmp;
    private Path home;
    private Path cwd;
    private Jobs jobs;
    private final List<String> log = new ArrayList<>();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    private final Harness harness = new Harness() {
        public String create(Path root) {
            assertEquals(cwd, root);
            return "session-" + log.size();
        }
        public ArrayNode list(Path root) { throw new UnsupportedOperationException(); }
        public ArrayNode history(String id, Path root) { throw new UnsupportedOperationException(); }
        public String run(String id, Path root, String prompt, Consumer<ObjectNode> sink) throws Exception {
            log.add(prompt);
            return switch (prompt) {
                case "stop" -> throw new AssertionError("Simulate abrupt worker termination");
                case "blocked" -> {
                    started.countDown();
                    assertTrue(release.await(30, TimeUnit.SECONDS));
                    yield "released";
                }
                case "fail" -> throw new IOException("untrusted detail");
                default -> prompt + " OK";
            };
        }
    };

    @BeforeEach void setup() throws Exception {
        home = tmp.toRealPath().resolve("state");
        cwd = Files.createDirectory(tmp.resolve("project")).toRealPath();
        jobs = new Jobs(harness, home, cwd);
    }

    @Test void persistsDeadlinesAndSkipsFutureOrCancelledJobs() throws Exception {
        jobs.submit("later", Instant.MAX);
        jobs.submit("now", Instant.EPOCH.plusSeconds(10));
        jobs.submit("fail", Instant.EPOCH);
        String cancelled = jobs.submit("cancel", Instant.EPOCH);
        Jobs resumed = new Jobs(harness, home, cwd);
        assertTrue(resumed.cancel(cancelled));
        assertFalse(jobs.cancel(cancelled));
        assertEquals(2, resumed.workDue());
        assertEquals(List.of("fail", "now"), log);
        assertEquals(0, jobs.workDue());
        var rows = jobs.list();
        assertEquals("queued", rows.at("/0/status").asText());
        assertEquals("completed", rows.at("/1/status").asText());
        assertEquals("now OK", rows.at("/1/result").asText());
        assertEquals("session-1", rows.at("/1/sessionId").asText());
        assertEquals("failed", rows.at("/2/status").asText());
        assertEquals("IOException", rows.at("/2/result").asText());
        assertEquals("cancelled", rows.at("/3/status").asText());
        assertTrue(new Jobs(harness, home, tmp).list().isEmpty());
    }

    @Test void locksWorkerWithoutBlockingQueueEdits() throws Exception {
        String active = jobs.submit("blocked", Instant.EPOCH);
        String cancel = jobs.submit("to cancel", Instant.EPOCH);
        Jobs peer = new Jobs(harness, home, cwd);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = pool.submit(jobs::workDue);
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertEquals(0, peer.workDue());
                assertEquals("running", peer.list().at("/0/status").asText());
                assertTrue(peer.cancel(cancel));
                peer.submit("new", Instant.EPOCH);
                assertTrue(peer.cancel(active));
                assertEquals("cancelled", peer.await(active, 3000).path("status").asText());
            } finally {
                release.countDown();
            }
            assertEquals(1, run.get(5, TimeUnit.SECONDS));
        }
        assertEquals(List.of("blocked"), log);
        assertEquals(1, peer.workDue());
        assertEquals(List.of("blocked", "new"), log);
    }

    /** Run a second JVM that shares no in-memory cancellation state with the worker. */
    public static void main(String[] args) throws Exception {
        var peer = new Jobs(new JobsTest().harness, Path.of(args[0]), Path.of(args[1]));
        if (!peer.cancel(args[2])) throw new IOException("Cancellation was not accepted");
    }

    @Test void cancelsRunningTaskFromAnotherProcess() throws Exception {
        String id = jobs.submit("blocked", Instant.EPOCH);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = pool.submit(jobs::workDue);
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                String bin = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
                var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", bin).toString(),
                        "-cp", System.getProperty("java.class.path"), JobsTest.class.getName(),
                        home.toString(), cwd.toString(), id).inheritIO().start();
                try {
                    assertTrue(process.waitFor(12, TimeUnit.SECONDS));
                    assertEquals(0, process.exitValue());
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                }
                assertEquals("cancelled", jobs.await(id, 5000).path("status").asText());
                assertEquals("cancelling", jobs.log(id).at("/3/status").asText());
                assertEquals(1, run.get(5, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
        }
    }

    @Test void continuousWorkerWaitAndTransitionHistory() throws Exception {
        String id = jobs.submit("hello", Instant.EPOCH);
        Jobs peer = new Jobs(harness, home, cwd);
        assertEquals("queued", peer.await(id, 0).path("status").asText());
        assertThrows(IOException.class, () -> new Jobs(harness, home, tmp).status(id));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var worker = pool.submit(() -> { jobs.workContinuously(25); return null; });
            try {
                assertEquals("hello OK", peer.await(id, 3000).path("result").asText());
                var entries = peer.log(id);
                assertEquals("queued", entries.at("/0/status").asText());
                assertEquals("completed", entries.at("/3/status").asText());
                assertEquals(3, entries.at("/3/seq").asLong());
                assertFalse(peer.cancel(id));
                String next = peer.submit("again", Instant.EPOCH);
                assertEquals("completed", peer.await(next, 3000).path("status").asText());
            } finally {
                worker.cancel(true);
            }
        }
    }

    @Test void neverReplaysAnAbandonedTask() throws Exception {
        jobs.submit("stop", Instant.EPOCH);
        jobs.submit("after", Instant.EPOCH);
        assertThrows(AssertionError.class, jobs::workDue);
        Jobs recovery = new Jobs(harness, home, cwd);
        assertEquals(1, recovery.workDue());
        assertEquals("interrupted", recovery.list().at("/0/status").asText());
        assertEquals("session-0", recovery.list().at("/0/sessionId").asText());
        assertEquals(List.of("stop", "after"), log);
        assertEquals(0, recovery.workDue());
    }

    @Test void limitsQueueAndEvictsOnlyTerminalJobs() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> jobs.submit(" ", Instant.EPOCH));
        assertThrows(IllegalArgumentException.class, () -> jobs.submit("答".repeat(6000), Instant.EPOCH));
        String first = jobs.submit("first", Instant.MAX);
        for (int i = 1; i < 128; i++) jobs.submit("later", Instant.MAX);
        assertThrows(IOException.class, () -> jobs.submit("more", Instant.MAX));
        assertTrue(jobs.cancel(first));
        jobs.submit("more", Instant.MAX);
        assertEquals(128, jobs.list().size());
        assertEquals("more", jobs.list().at("/127/prompt").asText());
    }

    @Test void refusesCorruptStateInsteadOfReinitializingIt() throws Exception {
        jobs.submit("original", Instant.MAX);
        Path queue;
        try (var files = Files.walk(home)) {
            queue = files.filter(p -> p.endsWith("queue.json")).findFirst().orElseThrow();
        }
        Files.writeString(queue, "not JSON");
        assertThrows(IOException.class, () -> jobs.submit("new", Instant.EPOCH));
        assertThrows(IOException.class, jobs::workDue);
        assertEquals("not JSON", Files.readString(queue));
    }

    @Test void refusesLinkedStorage() throws Exception {
        try {
            Files.createSymbolicLink(home, cwd);
        } catch (UnsupportedOperationException | IOException unsupported) {
            org.junit.jupiter.api.Assumptions.abort("No symbolic-link support");
        }
        assertThrows(IOException.class, () -> jobs.submit("task", Instant.EPOCH));
        assertFalse(Files.exists(cwd.resolve("jobs")));
    }
}
