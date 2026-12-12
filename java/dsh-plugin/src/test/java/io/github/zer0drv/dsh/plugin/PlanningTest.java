package io.github.zer0drv.dsh.plugin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class PlanningTest {
    @TempDir Path root;

    private static Tool get(Planning state, String tool) throws IOException {
        return state.tools().stream().filter(t -> t.name().equals(tool)).findFirst().orElseThrow();
    }

    private static ObjectNode todo(String text, String status) {
        var input = MAPPER.createObjectNode();
        input.putArray("todos").addObject().put("content", text).put("status", status);
        return input;
    }

    @Test void replaceAndResumeWithoutCrossingWorkspaceOrSession() throws Exception {
        var home = root.resolve("home");
        var state = new Planning(home, root, "../../not-a-path", null);
        var write = get(state, "todo_write");
        var read = get(state, "todo_read");
        String first = write.execute(todo(" step ", "pending"));
        assertEquals("step", MAPPER.readTree(first).at("/todos/0/content").asText());
        assertEquals(1, MAPPER.readTree(first).at("/counts/pending").asInt());
        var duplicate = todo("step", "pending");
        duplicate.withArray("todos").addObject().put("content", " step ").put("status", "completed");
        assertThrows(IllegalArgumentException.class, () -> write.execute(duplicate));
        var doubleActive = todo("a", "in_progress");
        doubleActive.withArray("todos").addObject().put("content", "b").put("status", "in_progress");
        assertThrows(IllegalArgumentException.class, () -> write.execute(doubleActive));
        assertThrows(IllegalArgumentException.class, () -> write.execute(todo("", "completed")));
        assertThrows(IllegalArgumentException.class, () -> write.execute(todo("ok", "done")));
        assertEquals(first, read.execute(MAPPER.createObjectNode()));
        var result = write.execute(todo("done", "completed"));
        var empty = MAPPER.createObjectNode();
        var resumed = new Planning(home, root, "../../not-a-path", null);
        assertEquals(result, get(resumed, "todo_read").execute(empty));
        var other = new Planning(home, Files.createDirectory(root.resolve("other")), "../../not-a-path", null);
        var next = new Planning(home, root, "other", null);
        for (var isolated : java.util.List.of(other, next)) {
            assertTrue(MAPPER.readTree(get(isolated, "todo_read").execute(empty)).path("todos").isEmpty());
        }
    }

    @Test void exactHumanApprovalRequired() throws Exception {
        var home = root.resolve("home");
        var state = new Planning(home, root, "s", null);
        assertFalse(state.active());
        assertEquals(2, state.tools().size());
        assertFalse(Files.exists(home));
        state.setActive(true);
        var plan = MAPPER.createObjectNode().put("plan", "# 标题\n\n说明");
        var exit = get(state, "exit_plan_mode");
        assertThrows(IllegalStateException.class, () -> exit.execute(plan));
        assertThrows(IllegalArgumentException.class, () -> exit.execute(plan.deepCopy().put("plan", "text")));
        assertThrows(IllegalArgumentException.class, () -> exit.execute(plan.deepCopy().put("plan", "# \u001b[0mtest")));
        var refused = new Planning(home, root, "s", ignored -> false);
        get(refused, "exit_plan_mode").execute(plan);
        assertTrue(state.active());
        AtomicReference<String> seen = new AtomicReference<>();
        var accepted = new Planning(home, root, "s", text -> {
            seen.set(text);
            return true;
        });
        get(accepted, "exit_plan_mode").execute(plan);
        assertEquals(plan.path("plan").asText(), seen.get());
        assertFalse(state.active());
        assertThrows(IllegalStateException.class, () -> exit.execute(plan));
    }

    @Test void staleReviewCannotApproveAReplacement() throws Exception {
        var state = new Planning(root, root, "s", null);
        state.setActive(true);
        var waiting = new Planning(root, root, "s", text -> {
            assertDoesNotThrow(() -> state.setActive(true));
            return true;
        });
        var exit = get(waiting, "exit_plan_mode");
        assertThrows(IllegalStateException.class, () -> exit.execute(MAPPER.createObjectNode().put("plan", "# One")));
        assertTrue(state.active());
    }
}
