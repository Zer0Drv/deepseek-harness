package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.security.Workspace;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Observations belong to one tool registry, never to the JVM as a whole. */
final class TextFiles {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    private final Workspace workspace;
    private final Map<Path, byte[]> observations = new HashMap<>();

    TextFiles(Workspace workspace) { this.workspace = workspace; }

    static String load(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Expected a regular file");
        if (Files.size(path) > MAX_BYTES) throw new IOException("File exceeds 2 MiB");
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("File exceeds 2 MiB");
            var text = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (text.indexOf(0) >= 0) throw new IOException("Binary file");
            return text;
        }
    }

    static void validate(String text) {
        if (text.indexOf(0) >= 0 || !UTF_8.newEncoder().canEncode(text) || text.getBytes(UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("Expected UTF-8 text up to 2 MiB");
        }
    }

    private static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    synchronized String read(Path file, int offset, int limit) throws IOException {
        String text = load(file);
        var lines = text.lines().iterator();
        var output = new StringBuilder();
        int number = 0;
        while (lines.hasNext()) {
            String line = lines.next();
            if (++number < offset) continue;
            if (number - offset >= limit || output.length() >= 48_000) {
                output.append("[more at offset ").append(number).append(']');
                break;
            }
            output.append(number).append('\t').append(shortLine(line)).append('\n');
        }
        observations.put(file, digest(text));
        return output.toString();
    }

    /** The editor counts an empty line after a final newline. Avoid allocating an array for every line. */
    synchronized String view(Path file, int first, int last) throws IOException {
        String text = load(file);
        int lineCount = 1 + (int) text.chars().filter(c -> c == '\n').count();
        if (last == -1) last = lineCount;
        if (first < 1 || last > lineCount || last < first) {
            throw new IllegalArgumentException("view_range must be within lines 1.." + lineCount);
        }
        var output = new StringBuilder();
        int start = 0;
        for (int line = 1; line <= last; line++) {
            int end = text.indexOf('\n', start);
            if (end == -1) end = text.length();
            if (line >= first) {
                if (output.length() >= 16_000) {
                    output.append("[truncated]");
                    break;
                }
                output.append(line).append('\t').append(shortLine(text.substring(start, end))).append('\n');
            }
            start = end + 1;
        }
        observations.put(file, digest(text));
        return output.toString();
    }

    synchronized String insert(Path file, int line, String content) throws IOException {
        String text = observed(file);
        if (line < 0) throw new IllegalArgumentException("insert_line cannot be negative");
        int start = 0;
        for (int i = 0; i < line; i++) {
            int end = text.indexOf('\n', start);
            if (end == -1) {
                if (i == line - 1) return write(file, text + "\n" + content, false);
                throw new IllegalArgumentException("insert_line exceeds file length");
            }
            start = end + 1;
        }
        return write(file, text.substring(0, start) + content + "\n" + text.substring(start), false);
    }

    static String shortLine(String line) {
        if (line.length() <= 2000) return line;
        int end = Character.isHighSurrogate(line.charAt(1999)) ? 1999 : 2000;
        return line.substring(0, end) + "…";
    }

    synchronized String observed(Path file) throws IOException {
        var previous = observations.get(file);
        if (previous == null) throw new IOException("Read this file first");
        String text = load(file);
        if (!Arrays.equals(previous, digest(text))) throw new IOException("File changed, read it again");
        return text;
    }

    synchronized String edit(Path file, String before, String after, boolean all) throws IOException {
        if (before.isEmpty()) throw new IllegalArgumentException("Empty old_string");
        String original = observed(file);
        int first = original.indexOf(before);
        if (first < 0) throw new IllegalArgumentException("No matching text");
        if (!all && original.indexOf(before, first + 1) >= 0) {
            throw new IllegalArgumentException("Multiple matches, provide more context or set replace_all");
        }
        long size = original.length();
        for (int i = first; i >= 0; i = original.indexOf(before, i + before.length())) {
            size += after.length() - before.length();
            if (size > MAX_BYTES) throw new IllegalArgumentException("Result too large");
        }
        return write(file, original.replace(before, after), false);
    }

    synchronized String write(Path file, String text, boolean createOnly) throws IOException {
        validate(text);
        file = workspace.resolve(file.toString(), true);
        boolean existing = Files.exists(file, NOFOLLOW_LINKS);
        if (existing) {
            if (createOnly) throw new IOException("File already exists");
            observed(file);
        } else if (observations.containsKey(file)) {
            throw new IOException("File removed since read");
        }
        Files.createDirectories(file.getParent());
        workspace.resolve(file.toString(), true);
        Path temp = Files.createTempFile(file.getParent(), ".dsh-", ".tmp");
        try {
            Files.writeString(temp, text, UTF_8, NOFOLLOW_LINKS);
            if (existing) {
                if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
                    Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(file, NOFOLLOW_LINKS));
                }
                workspace.resolve(file.toString(), true);
                observed(file);
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING);
            } else {
                Files.move(temp, file);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        observations.put(file, digest(text));
        return (existing ? "Updated file " : "Created file ") + file;
    }

    synchronized void delete(Path file) throws IOException {
        workspace.resolve(file.toString(), true);
        observed(file);
        Files.delete(file);
        observations.remove(file);
    }
}
