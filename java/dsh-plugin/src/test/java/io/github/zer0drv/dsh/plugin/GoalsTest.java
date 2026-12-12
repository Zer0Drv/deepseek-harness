package io.github.zer0drv.dsh.plugin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class GoalsTest {
    @TempDir Path root;

    private Goals open() throws IOException {
        return new Goals(root.resolve("home"), root, "test");
    }

    private static Tool tool(Goals goals, String name) {
        return goals.tools().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static ObjectNode update(Goals goals, String action) throws IOException {
        var item = goals.get().path("goal");
        return MAPPER.createObjectNode().put("goal_id", item.get("id").asText())
                .put("revision", item.get("revision").asLong()).put("action", action);
    }

    @Test void scopedRoundTripAndRevisionCheck() throws Exception {
        var goals = open();
        assertEquals("{\"goal\":null}", tool(goals, "get_goal").execute(MAPPER.createObjectNode()));
        assertFalse(Files.exists(root.resolve("home")));
        var create = tool(goals, "create_goal");
        var args = MAPPER.createObjectNode().put("objective", "  复核迁移  ").put("max_goal_rounds", 8);
        var first = MAPPER.readTree(create.execute(args));
        assertEquals("复核迁移", first.at("/goal/objective").asText());
        assertEquals("active", first.at("/goal/phase").asText());
        assertEquals(8, first.at("/goal/maxGoalRounds").asInt());
        assertEquals(0, first.at("/goal/roundsStarted").asInt());
        assertEquals("disarmed", first.get("activation").asText());
        assertThrows(IllegalStateException.class, () -> create.execute(args));
        assertEquals(first, open().command("/goal"));
        assertTrue(new Goals(root.resolve("home"), root, "../test").get().path("goal").isNull());
        Path second = Files.createDirectory(root.resolve("work"));
        assertTrue(new Goals(root.resolve("home"), second, "test").get().path("goal").isNull());
        var change = update(goals, "edit").put("objective", "second").put("max_goal_rounds", 9);
        var edit = tool(goals, "update_goal");
        edit.execute(change);
        assertThrows(IllegalStateException.class, () -> edit.execute(change));
        assertEquals(2, open().get().at("/goal/revision").asInt());
        assertEquals("second", open().get().at("/goal/objective").asText());
    }

    @Test void commandsAndModelRespectPauseAndCompletion() throws Exception {
        var goals = open();
        String initialId = goals.command("/goal pause after testing").at("/goal/id").asText();
        assertEquals("pause after testing", goals.get().at("/goal/objective").textValue());
        assertEquals("paused", goals.command("pause").at("/goal/phase").textValue());
        assertEquals("paused", goals.command("/goal edit 测试").at("/goal/phase").textValue());
        var edit = tool(goals, "update_goal");
        assertThrows(IllegalStateException.class, () -> edit.execute(update(goals, "resume")));
        assertEquals("active", goals.command("resume").at("/goal/phase").asText());
        var blocked = update(goals, "blocked");
        assertThrows(IllegalArgumentException.class, () -> edit.execute(blocked));
        edit.execute(blocked.put("blocked_reason", "Missing sample"));
        assertEquals("Missing sample", goals.get().at("/goal/blockedReason/message").textValue());
        edit.execute(update(goals, "resume"));
        assertTrue(goals.get().at("/goal/blockedReason").isMissingNode());
        edit.execute(update(goals, "complete"));
        assertEquals("complete", goals.get().at("/goal/phase").asText());
        assertThrows(IllegalStateException.class, () -> goals.command("resume"));
        assertNotEquals(initialId, goals.command("new objective").at("/goal/id").asText());
        assertTrue(goals.command("/goal clear").path("goal").isNull());
        assertTrue(open().get().path("goal").isNull());
    }

    @Test void invalidInputsPreserveGoal() throws Exception {
        var goals = open();
        var create = tool(goals, "create_goal");
        assertThrows(IllegalArgumentException.class, () -> create.execute(MAPPER.createObjectNode().put("objective", " ")));
        assertThrows(IllegalArgumentException.class, () -> create.execute(MAPPER.createObjectNode()
                .put("objective", "test").put("max_goal_rounds", 2.5)));
        var initial = goals.command("test");
        var change = tool(goals, "update_goal");
        assertThrows(IllegalArgumentException.class, () -> change.execute(update(goals, "clear")));
        assertThrows(IllegalArgumentException.class, () -> change.execute(update(goals, "edit")));
        assertThrows(IllegalArgumentException.class, () -> change.execute(update(goals, "pause").put("objective", "x")));
        assertThrows(IllegalArgumentException.class, () -> change.execute(update(goals, "complete").put("extra", true)));
        assertThrows(IllegalStateException.class, () -> change.execute(update(goals, "complete").put("goal_id", "other")));
        assertEquals(initial.toString(), goals.get().toString());
    }

    @Test void refusesLinkedDirectory() throws Exception {
        var goals = open();
        var other = Files.createDirectory(root.resolve("elsewhere"));
        var home = Files.createDirectory(root.resolve("home"));
        try {
            Files.createSymbolicLink(home.resolve("goals"), other);
        } catch (UnsupportedOperationException | IOException unavailable) {
            assumeTrue(false, "Symbolic links not available");
        }
        assertThrows(IOException.class, goals::get);
        assertThrows(IOException.class, () -> goals.command("should not write"));
        try (var paths = Files.list(other)) {
            assertTrue(paths.findAny().isEmpty());
        }
    }
}
