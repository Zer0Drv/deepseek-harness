package io.github.zer0drv.dsh.plugin;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.zer0drv.dsh.core.Tool;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static io.github.zer0drv.dsh.core.Json.MAPPER;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Explicit, process-local snapshot. The model supplies a registered name, never a filesystem path. */
public final class Skills implements Tool {
    private static final int MAX_ENTRIES = 1_024;
    private static final int MAX_SKILLS = 128;
    private static final int MAX_BYTES = 128 * 1024;
    private static final int MAX_HEADER = 16 * 1024;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern SEPARATOR = Pattern.compile("(?m)^---[ \\t]*$");

    private record Skill(String name, String description, String content) {}
    private final Map<String, Skill> catalog = new TreeMap<>();

    public Skills(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular skills directory");
        }
        Path root = directory.toRealPath();
        try (var entries = Files.list(root)) {
            var paths = entries.limit(MAX_ENTRIES + 1).toList();
            if (paths.size() > MAX_ENTRIES) throw new IOException("Too many entries in skills directory");
            for (var path : paths) {
                Path file;
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) file = path.resolve("SKILL.md");
                else if (path.getFileName().toString().endsWith(".md")) file = path;
                else continue;
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.toRealPath().equals(file)) continue;
                Skill skill = read(file);
                if (skill == null) continue;
                if (catalog.putIfAbsent(skill.name(), skill) != null) {
                    throw new IOException("Duplicate skill: " + skill.name());
                }
                if (catalog.size() > MAX_SKILLS) throw new IOException("Too many enabled skills");
            }
        }
        if (catalog.isEmpty()) throw new IOException("No valid model-callable skills in the selected directory");
    }

    private static Skill read(Path file) throws IOException {
        byte[] bytes;
        try (var stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            bytes = stream.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("Skill file exceeds 128 KiB: " + file.getFileName());
        String markdown = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                .replaceFirst("^\\uFEFF", "").replace("\r\n", "\n");
        var separators = SEPARATOR.matcher(markdown);
        if (!separators.lookingAt()) return null;
        int start = separators.end();
        if (!separators.find() || separators.start() - start > MAX_HEADER) return null;
        String body = markdown.substring(separators.end()).strip();
        if (body.isEmpty()) return null;

        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(12);
        options.setCodePointLimit(MAX_HEADER);
        var yaml = new Yaml(new SafeConstructor(options));
        try {
            Object header = yaml.load(markdown.substring(start, separators.start()));
            if (!(header instanceof Map<?, ?> data)
                    || !(data.get("name") instanceof String name)
                    || name.length() > 64 || !NAME.matcher(name).matches()
                    || !(data.get("description") instanceof String description) || description.isBlank()
                    || data.containsKey("disableModelInvocation") || data.containsKey("modelInvocable")
                    || data.containsKey("userInvocable")
                    || flag(data, "disable-model-invocation")) return null;
            flag(data, "user-invocable"); // Validate the human-facing flag without applying it to the model.
            String summary = description.strip().replaceAll("\\s+", " ");
            if (summary.codePointCount(0, summary.length()) > 240) {
                summary = summary.substring(0, summary.offsetByCodePoints(0, 239)) + "…";
            }
            return new Skill(name, summary, body);
        } catch (YAMLException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean flag(Map<?, ?> data, String key) {
        if (!data.containsKey(key)) return false;
        return switch (String.valueOf(data.get(key)).toLowerCase(Locale.ROOT)) {
            case "1", "true", "yes", "on" -> true;
            case "0", "false", "no", "off" -> false;
            default -> throw new IllegalArgumentException("Invalid skill invocation flag");
        };
    }

    @Override
    public String name() { return "skill"; }

    @Override
    public String description() {
        var text = new StringBuilder("Read the instructions for a matching local skill before acting.");
        catalog.forEach((name, skill) -> text.append("\n- ").append(name).append(": ").append(skill.description()));
        return text.toString();
    }

    @Override
    public ObjectNode schema() {
        var schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("name");
        var choices = schema.putObject("properties").putObject("name").put("type", "string").putArray("enum");
        catalog.keySet().forEach(choices::add);
        return schema;
    }

    @Override
    public String execute(ObjectNode input) {
        String name = input.path("name").textValue();
        if (input.size() != 1 || name == null || !catalog.containsKey(name)) {
            throw new IllegalArgumentException("Expected an exact name from the skill catalog");
        }
        return catalog.get(name).content();
    }
}
