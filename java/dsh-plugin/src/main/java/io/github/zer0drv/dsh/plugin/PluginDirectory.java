package io.github.zer0drv.dsh.plugin;

import io.github.zer0drv.dsh.core.Tool;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarFile;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Local management never executes providers or resolves dependencies. */
public final class PluginDirectory {
    private static final String DISABLED = ".disabled";
    private final Path directory;

    public PluginDirectory(Path directory) throws IOException {
        Files.createDirectories(directory);
        this.directory = checkedDirectory(directory);
    }

    static Path checkedDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Expected a plugin directory");
        return directory.toRealPath();
    }

    static void validate(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Expected a regular plugin JAR");
        try (var jar = new JarFile(path.toFile())) {
            var manifest = jar.getManifest();
            if (manifest != null && manifest.getMainAttributes().containsKey(Attributes.Name.CLASS_PATH)) {
                throw new IOException("Bundle plugin dependencies inside the JAR");
            }
            if (jar.getEntry("META-INF/services/" + Tool.class.getName()) == null
                    && jar.getEntry("META-INF/services/" + Plugin.class.getName()) == null) {
                throw new IOException("JAR has no Tool or Plugin service descriptor");
            }
        }
    }

    public List<String> list() throws IOException {
        try (var paths = Files.list(directory)) {
            return paths.filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS))
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".jar") || name.endsWith(".jar.disabled")).sorted().toList();
        }
    }

    public String install(Path source) throws IOException {
        var name = source.getFileName().toString();
        Path target = resolve(name);
        if (!name.endsWith(".jar") || !Files.isRegularFile(source, NOFOLLOW_LINKS)) {
            throw new IOException("Choose a local .jar file");
        }
        if (Files.exists(target, NOFOLLOW_LINKS) || Files.exists(resolve(name + DISABLED), NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(name);
        }
        Path staging = Files.createTempFile(directory, ".install-", ".tmp");
        try {
            Files.copy(source, staging, NOFOLLOW_LINKS, REPLACE_EXISTING);
            validate(staging);
            Files.move(staging, target);
        } finally {
            Files.deleteIfExists(staging);
        }
        return name;
    }

    public String disable(String name) throws IOException {
        if (!name.endsWith(".jar")) throw new IOException("Choose an enabled .jar filename");
        Files.move(existing(name), resolve(name + DISABLED));
        return name + DISABLED;
    }

    public String enable(String name) throws IOException {
        String active = name.endsWith(DISABLED) ? name.substring(0, name.length() - DISABLED.length()) : name;
        if (!active.endsWith(".jar")) throw new IOException("Choose a disabled JAR");
        var source = existing(active + DISABLED);
        validate(source);
        Files.move(source, resolve(active));
        return active;
    }

    public String remove(String name) throws IOException {
        Files.delete(existing(name));
        return name;
    }

    private Path existing(String name) throws IOException {
        Path path = resolve(name);
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Plugin not found: " + name);
        return path;
    }

    private Path resolve(String name) throws IOException {
        if ((!name.endsWith(".jar") && !name.endsWith(".jar.disabled")) || name.contains("/")
                || name.contains("\\") || name.contains(":") || name.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("Expected a single local plugin filename");
        }
        return directory.resolve(name);
    }
}
