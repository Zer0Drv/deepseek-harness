package io.github.zer0drv.dsh.tools;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class EditorTest {
    @TempDir Path root;

    private Tool editor() {
        return new WorkspaceTools(root, "workspace-write", null).tools().stream()
                .filter(t -> t.name().equals("str_replace_editor")).findFirst().orElseThrow();
    }

    private ObjectNode command(String action) throws IOException {
        return MAPPER.createObjectNode().put("path", root.toRealPath().resolve("file").toString()).put("command", action);
    }

    @Test void createsViewsAndInsertsAtBothEnds() throws Exception {
        var editor = editor();
        editor.execute(command("create").put("file_text", "b\nc"));
        assertThrows(IOException.class, () -> editor.execute(command("create").put("file_text", "ignored")));
        editor.execute(command("insert").put("new_str", "a").put("insert_line", 0));
        editor.execute(command("insert").put("new_str", "d").put("insert_line", 3));
        var view = command("view");
        view.putArray("view_range").add(2).add(-1);
        assertEquals("2\tb\n3\tc\n4\td\n", editor.execute(view));
        assertThrows(IllegalArgumentException.class, () -> editor.execute(command("insert").put("new_str", "z").put("insert_line", 8)));
    }

    @Test void validatesRangeAndRequiresFreshObservation() throws Exception {
        Path path = Files.writeString(root.resolve("file"), "x\ny");
        var editor = editor();
        var edit = command("str_replace").put("old_str", "x").put("new_str", "z");
        var view = command("view");
        view.putArray("view_range").add(1).add(3);
        assertThrows(IllegalArgumentException.class, () -> editor.execute(view));
        assertThrows(IOException.class, () -> editor.execute(edit));
        editor.execute(command("view").putNull("view_range"));
        Files.writeString(path, "x\ny\nz");
        assertThrows(IOException.class, () -> editor.execute(edit));
        editor.execute(command("view"));
        editor.execute(edit);
        assertEquals("z\ny\nz", Files.readString(path));
        assertThrows(IllegalArgumentException.class, () -> editor.execute(edit.put("old_str", "z")));
        assertThrows(SecurityException.class, () -> editor.execute(command("view").put("path", "../external")));
    }
}
