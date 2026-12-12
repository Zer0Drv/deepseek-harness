package io.github.zer0drv.dsh.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.security.Workspace;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Builds an inline Messages API image block from an explicitly selected workspace file. */
public final class Attachment {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SIDE = 4096;

    private Attachment() {}

    /** Rebase only the supplied root spelling (e.g. Windows 8.3 or a macOS /var alias).
     * Keep all descendants, including "..", for the normal workspace checks. */
    public static Path workspacePath(Path cwd, Path file) {
        if (file == null || !file.isAbsolute()) return file;
        Path supplied = cwd.toAbsolutePath().normalize();
        if (!file.startsWith(supplied) || file.equals(supplied)) return file;
        return file.subpath(supplied.getNameCount(), file.getNameCount());
    }

    public static ObjectNode image(Path cwd, Path file) throws IOException {
        return read(cwd, workspacePath(cwd, file));
    }

    static ObjectNode read(Path cwd, Path file) throws IOException {
        Path path;
        try {
            path = new Workspace(cwd, "read-only", null).resolve(file.toString(), false);
        } catch (SecurityException | IllegalArgumentException e) {
            throw new IOException("Image must be a permitted workspace file", e);
        }
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Image must be a regular file");
        byte[] bytes;
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("Image exceeds 2 MiB");
        String mime = identify(bytes);
        var block = MAPPER.createObjectNode().put("type", "image");
        block.putObject("source").put("type", "base64").put("media_type", mime)
                .put("data", Base64.getEncoder().encodeToString(bytes));
        return block;
    }

    // Inspect headers without allocating a decoded raster or writing temporary image files.
    private static String identify(byte[] bytes) throws IOException {
        var header = ByteBuffer.wrap(bytes);
        int size = bytes.length;
        if (size >= 12 && header.getInt(0) == 0x52494646 && header.getInt(8) == 0x57454250) {
            checkWebp(header.order(ByteOrder.LITTLE_ENDIAN));
            return "image/webp";
        }
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Expected PNG, JPEG, GIF or WebP");
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                boolean complete = switch (format) {
                    case "png" -> size >= 45 && header.getLong(size - 8) == 0x49454E44AE426082L;
                    case "jpeg" -> size >= 4 && header.getShort(size - 2) == (short) 0xffd9;
                    case "gif" -> size >= 14 && bytes[size - 1] == 0x3b;
                    default -> false;
                };
                if (!complete) throw new IOException("Unsupported or truncated image");
                if (format.equals("gif")) {
                    // A small first frame may lie inside a much larger logical screen.
                    header.order(ByteOrder.LITTLE_ENDIAN);
                    checkDimensions(Short.toUnsignedInt(header.getShort(6)), Short.toUnsignedInt(header.getShort(8)));
                }
                reader.setInput(input, true, true);
                checkDimensions(reader.getWidth(0), reader.getHeight(0));
                return "image/" + format;
            } finally {
                reader.dispose();
            }
        }
    }

    // JDK ImageIO has no standard WebP reader. Inspect the first RIFF image or canvas chunk.
    private static void checkWebp(ByteBuffer header) throws IOException {
        int size = header.limit();
        if (size < 26 || header.getInt(4) != size - 8) throw new IOException("Invalid WebP length");
        int chunkLength = header.getInt(16);
        if (chunkLength < 5 || chunkLength > size - 20) throw new IOException("Invalid WebP chunk");
        switch (header.getInt(12)) {
            case 0x20385056 -> { // VP8
                if (chunkLength < 10 || (header.getInt(23) & 0xffffff) != 0x2a019d) {
                    throw new IOException("Invalid VP8 frame");
                }
                checkDimensions(header.getShort(26) & 0x3fff, header.getShort(28) & 0x3fff);
            }
            case 0x4c385056 -> { // VP8L
                if (header.get(20) != 0x2f) throw new IOException("Invalid VP8L frame");
                int flags = header.getInt(21);
                checkDimensions((flags & 0x3fff) + 1, ((flags >>> 14) & 0x3fff) + 1);
            }
            case 0x58385056 -> { // VP8X
                if (chunkLength != 10 || size < 38) throw new IOException("Invalid WebP canvas");
                checkDimensions((header.getInt(24) & 0xffffff) + 1, (header.getInt(27) & 0xffffff) + 1);
            }
            default -> throw new IOException("Unsupported WebP frame");
        }
    }

    private static void checkDimensions(int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > MAX_SIDE || height > MAX_SIDE) {
            throw new IOException("Image dimensions must be between 1 and 4096 pixels per side");
        }
    }
}
