package io.github.zer0drv.dsh.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SkillsTest {
    @TempDir Path tmp;

    @Test
    void discoverSortedFlatAndBundledSkillsWithoutDisclosingBodies() throws Exception {
        var folder = Files.createDirectory(tmp.resolve("skill"));
        var file = folder.resolve("SKILL.md");
        Files.writeString(file, """
                ---
                name: z-example
                description: >
                  Folded
                  description
                user-invocable: false
                ---
                # 说明
                ---
                不执行代码
                """);
        Files.writeString(tmp.resolve("a.md"), "\uFEFF---\r\nname: a\r\ndescription: brief\r\n---\r\nBody\r\n");
        var skills = new Skills(tmp);
        assertEquals("skill", skills.name());
        assertEquals("[\"a\",\"z-example\"]", skills.schema().at("/properties/name/enum").toString());
        assertTrue(skills.description().contains("Folded description"));
        assertFalse(skills.description().contains("不执行代码"));
        assertEquals("Body", skills.execute(MAPPER.createObjectNode().put("name", "a")));
        Files.writeString(file, "Changed after launch");
        assertEquals("# 说明\n---\n不执行代码", skills.execute(MAPPER.createObjectNode().put("name", "z-example")));
        assertThrows(IllegalArgumentException.class,
                () -> skills.execute(MAPPER.createObjectNode().put("name", "../a.md")));
        assertThrows(IllegalArgumentException.class,
                () -> skills.execute(MAPPER.createObjectNode().put("name", "a").put("path", "other")));
    }

    @Test
    void hiddenAndMalformedEntriesAreNotExposed() throws Exception {
        Files.writeString(tmp.resolve("visible.md"), entry("visible", "disable-model-invocation: no"));
        int n = 0;
        for (String extra : new String[]{"disable-model-invocation: 'YES'", "disable-model-invocation: 1",
                "disable-model-invocation: unknown", "user-invocable: 3", "modelInvocable: false",
                "disable-model-invocation: true\ndisable-model-invocation: false", "metadata: !!java.lang.String test",
                "metadata: [invalid"}) {
            Files.writeString(tmp.resolve(n + ".md"), entry("hidden-" + n, extra));
            n++;
        }
        Files.writeString(tmp.resolve("name.md"), entry("../x", ""));
        Files.writeString(Files.createDirectories(tmp.resolve("nested/inner")).resolve("SKILL.md"), entry("deep", ""));
        var skills = new Skills(tmp);
        assertEquals("[\"visible\"]", skills.schema().at("/properties/name/enum").toString());
        assertThrows(IllegalArgumentException.class,
                () -> skills.execute(MAPPER.createObjectNode().put("name", "hidden-0")));
    }

    @Test
    void rejectDuplicatesAndOversizedFiles() throws Exception {
        Files.writeString(tmp.resolve("a.md"), entry("same", ""));
        Files.writeString(tmp.resolve("b.md"), entry("same", ""));
        assertThrows(IOException.class, () -> new Skills(tmp));
        Files.writeString(tmp.resolve("b.md"), entry("huge", "") + "x".repeat(128 * 1024));
        assertThrows(IOException.class, () -> new Skills(tmp));
    }

    @Test
    void rejectSymbolicLinksAtEveryScannedLevel() throws Exception {
        var root = Files.createDirectory(tmp.resolve("root"));
        var outside = Files.createDirectory(tmp.resolve("outside"));
        var secret = Files.writeString(outside.resolve("SKILL.md"), entry("outside", ""));
        try {
            Files.createSymbolicLink(root.resolve("alias.md"), secret);
        } catch (UnsupportedOperationException | IOException unavailable) {
            assumeTrue(false, "Symbolic links unavailable on this platform");
        }
        Files.createSymbolicLink(root.resolve("dir"), outside);
        Files.createSymbolicLink(Files.createDirectory(root.resolve("nested")).resolve("SKILL.md"), secret);
        assertThrows(IOException.class, () -> new Skills(root));
        assertThrows(IOException.class, () -> new Skills(root.resolve("dir")));
    }

    private static String entry(String name, String extra) {
        return "---\nname: " + name + "\ndescription: Example\n" + extra + "\n---\nSome text.";
    }
}
