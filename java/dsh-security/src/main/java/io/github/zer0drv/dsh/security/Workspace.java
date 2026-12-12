package io.github.zer0drv.dsh.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/** File capability rooted at a physical directory. Never follows child symlinks. */
public final class Workspace {
    private final Path root;
    private final boolean writable;
    private final boolean shell;
    private final Predicate<String> approve;
    private static final Set<String> PRIVATE = Set.of(
            ".git", ".ssh", ".gnupg", ".aws", ".config", ".dsh", ".dsh-java",
            ".netrc", ".npmrc", ".pypirc", ".git-credentials", "id_rsa", "id_ed25519");

    public Workspace(Path cwd, String mode, Predicate<String> approve) {
        try {
            root = cwd.toRealPath();
            if (!Files.isDirectory(root)) throw new IllegalArgumentException("Workspace must be a directory");
        } catch (IOException ex) {
            throw new IllegalArgumentException("Workspace unavailable", ex);
        }
        shell = "danger-full-access".equals(mode);
        writable = shell || "workspace-write".equals(mode);
        if (!writable && mode != null && !"read-only".equals(mode)) {
            throw new IllegalArgumentException("Unknown permission mode");
        }
        this.approve = approve;
    }

    public Path root() { return root; }
    public boolean writable() { return writable; }
    public boolean shellEnabled() { return shell && approve != null; }

    public void approveShell(String request) {
        if (!shellEnabled() || !approve.test(request)) {
            throw new SecurityException("Shell operation not approved");
        }
    }

    public static boolean hidden(Path segment) {
        var name = segment.getFileName().toString().toLowerCase(Locale.ROOT);
        return PRIVATE.contains(name) || name.equals(".env") || name.startsWith(".env.")
                || name.endsWith(".pem") || name.endsWith(".key") || name.contains(":")
                || name.endsWith(" ") || (name.endsWith(".") && !name.equals("."));
    }

    public Path resolve(String raw, boolean writing) throws IOException {
        if (writing && !writable) throw new SecurityException("Read-only workspace");
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Missing path");
        Path input = Path.of(raw);
        for (Path component : input) {
            if (component.toString().equals("..")) throw new SecurityException("Parent traversal denied");
        }
        Path target = root.resolve(input).normalize();
        if (!target.startsWith(root) || (writing && root.equals(target))) {
            throw new SecurityException("Path outside workspace or unwritable root");
        }
        // Recheck the root itself as well as descendant components on every call.
        Path current = root;
        if (!root.toRealPath().equals(root)) throw new SecurityException("Workspace has changed");
        if (target.equals(root)) return root;
        for (Path component : root.relativize(target)) {
            if (hidden(component)) throw new SecurityException("Protected path");
            current = current.resolve(component);
            if (writing && Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) continue;
            var attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if ((!attrs.isDirectory() && !attrs.isRegularFile()) || !current.toRealPath().equals(current)) {
                throw new SecurityException("Links and special files are not allowed");
            }
            if (attrs.isRegularFile() && current.getFileSystem().supportedFileAttributeViews().contains("unix")
                    && ((Number) Files.getAttribute(current, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() != 1) {
                throw new SecurityException("Hard-linked files are not allowed");
            }
        }
        return target;
    }
}
