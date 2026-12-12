package io.github.zer0drv.dsh.tools;

import com.google.re2j.Pattern;
import io.github.zer0drv.dsh.security.Workspace;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static java.nio.file.FileVisitResult.*;

final class Search {
    private final Workspace workspace;

    Search(Workspace workspace) { this.workspace = workspace; }

    String list(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            List<String> files = entries.filter(f -> !Workspace.hidden(f) && !Files.isSymbolicLink(f))
                    .limit(201)
                    .map(f -> f.getFileName() + (Files.isDirectory(f) ? "/" : ""))
                    .sorted().toList();
            return String.join("\n", files.subList(0, Math.min(files.size(), 200)))
                    + (files.size() > 200 ? "\n[truncated]" : "");
        }
    }

    // Translate a bounded glob subset to RE2 rather than backtracking over user-supplied patterns.
    static Pattern glob(String input) {
        if (input.length() > 512) throw new IllegalArgumentException("Glob exceeds 512 characters");
        StringBuilder regex = new StringBuilder(input.contains("/") ? "" : "(?:.*/)?");
        boolean alternatives = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (input.startsWith("**/", i)) {
                regex.append("(?:.*/)?");
                i += 2;
            } else if (input.startsWith("**", i)) {
                regex.append(".*");
                i++;
            } else if (c == '*') regex.append("[^/]*");
            else if (c == '?') regex.append("[^/]");
            else if (c == '{' && !alternatives) {
                alternatives = true;
                regex.append("(?:");
            } else if (c == '}' && alternatives) {
                alternatives = false;
                regex.append(")");
            } else if (c == ',' && alternatives) regex.append("|");
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(regex.toString());
    }

    String find(Path start, String include, String expression) throws IOException, InterruptedException {
        Pattern glob = glob(include);
        if (expression != null && expression.length() > 512) throw new IllegalArgumentException("Regex too long");
        Pattern regex = expression == null ? null : Pattern.compile(expression);
        var results = new ArrayList<String>();
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        var visitor = new SimpleFileVisitor<Path>() {
            boolean truncated;
            int count;
            int chars;
            long bytes;

            private boolean stop() {
                if (++count > 50_000 || bytes > 128L * 1024 * 1024 || results.size() >= 200 || chars >= 48_000
                        || Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) {
                    truncated = true;
                }
                return truncated;
            }

            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (stop()) return TERMINATE;
                if (!dir.equals(start) && Workspace.hidden(dir)) return SKIP_SUBTREE;
                return CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException error) {
                return stop() ? TERMINATE : CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (stop()) return TERMINATE;
                if (!attrs.isRegularFile() || Workspace.hidden(file)) return CONTINUE;
                var relative = file.equals(start) ? file.getFileName() : start.relativize(file);
                if (!glob.matcher(relative.toString().replace(java.io.File.separatorChar, '/')).matches()) return CONTINUE;
                String label = workspace.root().relativize(file).toString().replace(java.io.File.separatorChar, '/');
                if (regex == null) {
                    results.add(label);
                    chars += label.length();
                } else {
                    if (attrs.size() > TextFiles.MAX_BYTES) return CONTINUE;
                    bytes += attrs.size();
                    String text;
                    try {
                        text = TextFiles.load(workspace.resolve(file.toString(), false));
                    } catch (IOException | SecurityException excluded) {
                        return CONTINUE;
                    }
                    int n = 0;
                    for (var it = text.lines().iterator(); it.hasNext();) {
                        var line = it.next();
                        n++;
                        if (n % 512 == 0 && stop()) return TERMINATE;
                        if (!regex.matcher(line).find()) continue;
                        var item = label + ":" + n + ":" + TextFiles.shortLine(line);
                        results.add(item);
                        chars += item.length();
                        if (stop()) return TERMINATE;
                    }
                }
                return CONTINUE;
            }
        };
        Files.walkFileTree(start, visitor);
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (regex == null) results.sort(Comparator.naturalOrder());
        if (visitor.truncated) results.add("[truncated]");
        return String.join("\n", results);
    }
}
