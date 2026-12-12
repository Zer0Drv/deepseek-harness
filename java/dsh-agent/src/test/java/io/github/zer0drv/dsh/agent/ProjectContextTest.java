package io.github.zer0drv.dsh.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

class ProjectContextTest {
    @TempDir Path root;

    @Test void disabledFlagsNeverTouchTheFilesystem() throws Exception {
        Path absent = root.resolve("not-a-workspace");
        String prompt = "read @missing.txt";
        assertEquals(prompt, ProjectContext.expand(absent, prompt, false, false));
        assertEquals(prompt, ProjectContext.expand(root, prompt, true, false));
        String email = "mail user@example.org or @ someone";
        assertEquals(email, ProjectContext.expand(absent, email, false, true));
    }

    @Test void optInsAreIndependentAndNeverRecurse() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "Use UTF-8\n@other.md");
        Files.writeString(root.resolve("other.md"), "never automatically included");
        Files.createDirectory(root.resolve("docs"));
        Files.writeString(root.resolve("docs/a file.txt"), "data\n\"quoted\"\n@other.md");
        String prompt = "Summarize @\"docs/a file.txt\" @\"docs/a file.txt\"";
        String instructions = ProjectContext.expand(root, prompt, true, false);
        assertTrue(instructions.contains("Use UTF-8"));
        assertFalse(instructions.contains("quoted"));
        assertFalse(instructions.contains("never automatically included"));
        String refs = ProjectContext.expand(root, prompt, false, true);
        assertFalse(refs.contains("Use UTF-8"));
        assertFalse(refs.contains("never automatically included"));
        String expanded = ProjectContext.expand(root, prompt, true, true);
        assertTrue(expanded.startsWith(prompt));
        var entries = MAPPER.readTree(expanded.substring(expanded.lastIndexOf('\n') + 1));
        assertEquals(2, entries.size());
        assertEquals("project_guidance", entries.at("/0/kind").asText());
        assertEquals("file", entries.at("/1/kind").asText());
        assertEquals("data\n\"quoted\"\n@other.md", entries.at("/1/content").asText());
    }

    @Test void rejectsInvalidMentionsAndProtectedPaths() throws Exception {
        Files.writeString(root.resolve(".env"), "private");
        Files.writeString(root.resolve("example"), "private");
        Files.createDirectory(root.resolve("dir"));
        for (String input : new String[]{"@.env", "@./.env", "@../example", "@dir", "@dir/../example",
                "@/etc/hosts", "@C:\\Users\\example", "@.git/config", "@missing", "@\"unterminated",
                "@\"bad\nname\"", "@\"example\"extra", "@" + root.resolve("example").toAbsolutePath()}) {
            assertThrows(IOException.class, () -> ProjectContext.expand(root, input, false, true), input);
        }
    }

    @Test void enforcesPerFileAndAggregateBudgetsWithoutTruncation() throws Exception {
        String content = "x".repeat(32768);
        Files.writeString(root.resolve("one"), content);
        Files.writeString(root.resolve("two"), content);
        Files.writeString(root.resolve("three"), "字");
        Files.writeString(root.resolve("large"), content + "!");
        assertTrue(ProjectContext.expand(root, "@one @two", false, true).contains(content));
        assertThrows(IOException.class, () -> ProjectContext.expand(root, "@one @two @three", false, true));
        assertThrows(IOException.class, () -> ProjectContext.expand(root, "@large", false, true));
        var count = assertThrows(IOException.class, () ->
                ProjectContext.expand(root, "@1 @2 @3 @4 @5 @6 @7 @8 @9", false, true));
        assertTrue(count.getMessage().contains("eight"));
    }

    @Test void rejectsBinaryAndInvalidUtf8() throws Exception {
        Files.write(root.resolve("bin"), new byte[]{0, 1});
        Files.write(root.resolve("bad"), new byte[]{(byte) 0xff});
        assertThrows(IOException.class, () -> ProjectContext.expand(root, "@bin", false, true));
        assertThrows(IOException.class, () -> ProjectContext.expand(root, "@bad", false, true));
    }

    @Test void rejectsSymlinksIncludingGuidance() throws Exception {
        Files.createDirectory(root.resolve("docs"));
        Files.writeString(root.resolve("docs/note"), "private");
        try {
            Files.createSymbolicLink(root.resolve("AGENTS.md"), root.resolve("docs/note"));
            Files.createSymbolicLink(root.resolve("dir"), root.resolve("docs"));
        } catch (UnsupportedOperationException | IOException unsupported) {
            org.junit.jupiter.api.Assumptions.abort("No symlink support");
        }
        assertThrows(IOException.class, () -> ProjectContext.expand(root, "task", true, false));
        assertThrows(IOException.class, () -> ProjectContext.expand(root, "@dir/note", false, true));
    }
}
