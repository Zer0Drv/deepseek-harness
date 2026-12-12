package io.github.zer0drv.dsh.agent;

import io.github.zer0drv.dsh.session.Sessions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AttachmentTest {
    @TempDir Path cwd;

    private byte[] image(String format, int width) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var raster = new BufferedImage(width, 1, BufferedImage.TYPE_INT_RGB);
        assertTrue(ImageIO.write(raster, format, bytes));
        return bytes.toByteArray();
    }

    @Test
    void sendsEachAllowedTypeWithoutTrustingExtension() throws Exception {
        for (var format : new String[] {"gif", "jpeg", "png", "webp"}) {
            var bytes = format.equals("webp") ? Base64.getDecoder().decode(
                    "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAUAmJaQAA3AA/v02aAA=") : image(format, 1);
            var path = Files.write(cwd.resolve("image.bin"), bytes);
            var block = Attachment.image(cwd, path.getFileName());
            assertEquals("image", block.path("type").asText());
            assertEquals("base64", block.at("/source/type").asText());
            assertEquals("image/" + format, block.at("/source/media_type").asText());
            assertArrayEquals(bytes, Base64.getDecoder().decode(block.at("/source/data").asText()));
            assertFalse(block.toString().contains("image.bin"));
        }
    }

    @Test
    void onlyCurrentTurnIncludesImageBytesEvenAcrossToolSteps() throws Exception {
        var file = Files.write(cwd.resolve("example.png"), image("png", 1));
        String encoded = Base64.getEncoder().encodeToString(Files.readAllBytes(file));
        var calls = new AtomicInteger();
        var agent = new Agent(new Sessions(cwd.resolve("home")), (system, messages, tools, text) -> {
            if (calls.incrementAndGet() <= 2) {
                assertEquals(encoded, messages.at("/0/content/1/source/data").asText());
            } else {
                assertFalse(messages.toString().contains(encoded));
                assertTrue(messages.toString().contains("[Image unavailable]"));
            }
            return new DemoModel().complete(system, messages, tools, text);
        });
        String id = agent.create(cwd);
        agent.run(id, cwd, "/list", file, event -> {});
        assertEquals(2, calls.get());
        assertFalse(agent.history(id, cwd).toString().contains(encoded));
        agent.run(id, cwd, "continue", event -> {});
        assertEquals(3, calls.get());
    }

    @Test
    void rejectsInvalidOrOversizedInput() throws Exception {
        var path = Files.writeString(cwd.resolve("not-real.png"), "not an image");
        assertThrows(IOException.class, () -> Attachment.image(cwd, path));
        Files.write(path, image("png", 4097));
        assertThrows(IOException.class, () -> Attachment.image(cwd, path));
        Files.write(path, new byte[2 * 1024 * 1024 + 1]);
        var e = assertThrows(IOException.class, () -> Attachment.image(cwd, path));
        assertTrue(e.getMessage().contains("2 MiB"));
        Files.write(path, Base64.getDecoder().decode("UklGRiQAAABXRUJQ"));
        assertThrows(IOException.class, () -> Attachment.image(cwd, path));
    }

    @Test
    void enforcesWorkspaceBoundary() throws Exception {
        var workspace = Files.createDirectory(cwd.resolve("inside"));
        var bytes = image("png", 1);
        var outside = Files.write(cwd.resolve("outside.png"), bytes);
        Files.write(workspace.resolve(".env"), bytes);
        assertThrows(IOException.class, () -> Attachment.image(workspace, outside));
        assertThrows(IOException.class, () -> Attachment.image(workspace, Path.of("../outside.png")));
        assertThrows(IOException.class, () -> Attachment.image(workspace, Path.of(".env")));
        assertThrows(IOException.class, () -> Attachment.image(workspace, workspace));
    }

    @Test
    void acceptsWorkspaceAliasButNeverFollowsChildLinksOrParentSteps() throws Exception {
        Path physical = Files.createDirectory(cwd.resolve("physical"));
        Path alias = cwd.resolve("alias");
        byte[] bytes = image("png", 1);
        Files.write(physical.resolve("safe.png"), bytes);
        Files.write(cwd.resolve("outside.png"), bytes);
        Path child = physical.resolve("child.png");
        try {
            Files.createSymbolicLink(alias, physical);
            Files.createSymbolicLink(child, cwd.resolve("outside.png"));
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "Symbolic links unavailable");
        }
        var block = Attachment.image(alias, alias.resolve("safe.png"));
        assertArrayEquals(bytes, Base64.getDecoder().decode(block.at("/source/data").asText()));
        var agent = new Agent(new Sessions(cwd.resolve("state")), new DemoModel());
        assertEquals("[Demo] photo", agent.run(agent.create(alias), alias, "photo", alias.resolve("safe.png"), e -> {}));
        assertThrows(IOException.class, () -> Attachment.image(alias, alias.resolve("child.png")));
        assertThrows(IOException.class, () -> Attachment.image(alias, alias.resolve("../outside.png")));
        assertThrows(IOException.class, () -> Attachment.image(alias, alias.resolve("dir/../safe.png")));
    }

    @Test
    void rejectsLinkedFiles() throws Exception {
        var source = Files.write(cwd.resolve("original.png"), image("png", 1));
        var link = cwd.resolve("link.png");
        try {
            Files.createSymbolicLink(link, source);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "Symbolic links unavailable");
        }
        assertThrows(IOException.class, () -> Attachment.image(cwd, link));
    }
}
