package io.github.zer0drv.dsh.tools;

import io.github.zer0drv.dsh.security.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Preflight the entire patch. Each replacement is atomic, the batch is not. */
final class Patch {
    private static final String ADD = "*** Add File: ";
    private static final String REMOVE = "*** Delete File: ";
    private static final String UPDATE = "*** Update File: ";
    private static final String MOVE = "*** Move to: ";
    private final Workspace workspace;
    private final TextFiles files;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final Set<Path> touched = new HashSet<>();
    private record Change(Path source, Path destination, String text) {}

    Patch(Workspace workspace, TextFiles files) {
        this.workspace = workspace;
        this.files = files;
    }

    String apply(String patch) throws IOException, InterruptedException {
        TextFiles.validate(patch);
        patch.lines().limit(50_001).forEach(lines::add);
        require(lines.size() <= 50_000, "Too many lines in patch");
        require("*** Begin Patch".equals(lines.pollFirst()) && "*** End Patch".equals(lines.pollLast()),
                "Expected *** Begin Patch and *** End Patch");
        require(!lines.isEmpty(), "Empty patch");
        var changes = new ArrayList<Change>();
        while (!lines.isEmpty()) {
            require(changes.size() < 32, "Too many files in patch");
            var header = lines.remove();
            if (header.startsWith(ADD)) {
                Path dest = path(header.substring(ADD.length()), true);
                var text = new StringBuilder();
                while (!lines.isEmpty() && lines.peek().startsWith("+")) {
                    text.append(lines.remove().substring(1)).append('\n');
                }
                changes.add(new Change(null, dest, text.toString()));
            } else if (header.startsWith(REMOVE)) {
                Path source = path(header.substring(REMOVE.length()), false);
                files.observed(source);
                changes.add(new Change(source, null, null));
            } else if (header.startsWith(UPDATE)) {
                Path source = path(header.substring(UPDATE.length()), false);
                Path dest = !lines.isEmpty() && lines.peek().startsWith(MOVE)
                        ? path(lines.remove().substring(MOVE.length()), true) : source;
                var original = files.observed(source);
                var updated = update(original, !dest.equals(source));
                TextFiles.validate(updated);
                changes.add(new Change(source, dest, updated));
            } else {
                throw new IllegalArgumentException("Invalid patch operation");
            }
        }
        var done = new ArrayList<String>();
        for (Change change : changes) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Changes committed: " + done);
            try {
                if (change.destination != null) {
                    done.add(files.write(change.destination, change.text, !change.destination.equals(change.source)));
                }
                if (change.source != null && !change.source.equals(change.destination)) {
                    files.delete(change.source);
                    done.add("Deleted file " + change.source);
                }
            } catch (IOException failure) {
                throw new IOException("Patch stopped after " + done + ". " + failure.getMessage(), failure);
            }
        }
        return String.join("\n", done);
    }

    private Path path(String name, boolean creating) throws IOException {
        Path file = workspace.resolve(name, true);
        for (Path other : touched) {
            require(!file.startsWith(other) && !other.startsWith(file), "Conflicting paths in patch");
        }
        touched.add(file);
        if (creating) require(Files.notExists(file), "Destination exists or inaccessible");
        return file;
    }

    private String update(String text, boolean moving) {
        require(text.lines().limit(100_001).count() <= 100_000, "Too many lines to patch");
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> src = text.lines().toList();
        var out = new ArrayList<String>();
        int offset = 0;
        int hunks = 0;
        while (!lines.isEmpty() && !lines.peek().startsWith("*** ")) {
            require(++hunks <= 100, "Too many hunks");
            String marker = lines.remove();
            require(marker.equals("@@") || marker.startsWith("@@ "), "Expected @@");
            if (marker.startsWith("@@ ")) {
                int anchor = src.subList(offset, src.size()).indexOf(marker.substring(3));
                require(anchor >= 0, "Context anchor not found");
                out.addAll(src.subList(offset, offset + anchor + 1));
                offset += anchor + 1;
            }
            var before = new ArrayList<String>();
            var after = new ArrayList<String>();
            while (!lines.isEmpty() && !lines.peek().startsWith("@@") && !lines.peek().startsWith("*** ")) {
                String line = lines.remove();
                require(!line.isEmpty() && " +-".indexOf(line.charAt(0)) >= 0, "Invalid hunk line");
                if (!line.startsWith("+")) before.add(line.substring(1));
                if (!line.startsWith("-")) after.add(line.substring(1));
            }
            boolean eof = "*** End of File".equals(lines.peek());
            if (eof) lines.remove();
            require(!before.isEmpty() || eof || src.isEmpty(), "Include unchanged context for insertions");
            int last = src.size() - before.size();
            int match;
            if (eof || before.isEmpty()) {
                require(last >= offset && src.subList(last, src.size()).equals(before), "EOF hunk not found");
                match = last;
            } else {
                match = uniqueMatch(src, offset, before);
            }
            out.addAll(src.subList(offset, match));
            out.addAll(after);
            offset = match + before.size();
        }
        if (moving && hunks == 0) return text;
        require(hunks != 0, "Missing update hunk");
        out.addAll(src.subList(offset, src.size()));
        return String.join(newline, out) + (!out.isEmpty() && (text.isEmpty() || text.endsWith("\n")) ? newline : "");
    }

    /** Linear matching even when a hunk repeats the same context thousands of times. */
    private static int uniqueMatch(List<String> src, int offset, List<String> pattern) {
        int[] prefix = new int[pattern.size()];
        for (int i = 1, n = 0; i < pattern.size(); i++) {
            while (n > 0 && !pattern.get(i).equals(pattern.get(n))) n = prefix[n - 1];
            if (pattern.get(i).equals(pattern.get(n))) n++;
            prefix[i] = n;
        }
        int match = -1;
        for (int i = offset, n = 0; i < src.size(); i++) {
            while (n > 0 && !src.get(i).equals(pattern.get(n))) n = prefix[n - 1];
            if (src.get(i).equals(pattern.get(n))) n++;
            if (n == pattern.size()) {
                require(match < 0, "Multiple matching hunks, include more context");
                match = i + 1 - n;
                n = prefix[n - 1];
            }
        }
        require(match >= 0, "Hunk not found");
        return match;
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new IllegalArgumentException(error);
    }
}
