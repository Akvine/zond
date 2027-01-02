package ru.akvine.zond.loaders;

import ru.akvine.zond.parsers.GradleScript;
import ru.akvine.zond.parsers.GradleScript.Statement;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Связанные скрипты и плагины сборки. Читаем только статически заданные локальные пути. */
public final class GradleAppliedScripts {
    private static final Pattern APPLY = Pattern.compile(
            "apply\\s*\\(?\\s*from\\s*[:=]\\s*(?:file\\s*\\(\\s*)?['\"]([^'\"]+)['\"]\\s*\\)?\\s*\\)?");
    private static final Pattern PLUGIN = Pattern.compile(
            "(?:apply\\s*\\(?\\s*plugin\\s*[:=]|id\\s*\\(?)\\s*['\"]([\\w.-]+)['\"]\\s*\\)?");
    private static final Pattern ATTRIBUTE = Pattern.compile("(id|implementationClass)\\s*=\\s*['\"]([\\w.-]+)['\"]");
    private static final int MAX_FILES = 64;
    private static final int MAX_DEPTH = 10;
    private static final int MAX_STATEMENTS = 64_000;
    private static final long MAX_BYTES = 1_048_576;
    private final Path root;
    private final Map<Path, GradleProjectBlocks> scripts = new HashMap<>();
    private final Map<String, List<String>> plugins = new HashMap<>();
    private final Map<String, String> classes = new HashMap<>();

    public GradleAppliedScripts(Path root) {
        this.root = root;
        for (String file : List.of("buildSrc/build.gradle", "buildSrc/build.gradle.kts")) {
            read(root.resolve(file)).ifPresent(this::plugins);
        }
    }

    private void plugins(String script) {
        Map<List<String>, Map<String, String>> definitions = new LinkedHashMap<>();
        for (GradleScript.Scoped item : GradleScript.scoped(script)) {
            Matcher property = ATTRIBUTE.matcher(item.statement().text());
            if (item.blocks().contains("gradlePlugin") && item.blocks().contains("plugins") && property.matches()) {
                definitions.computeIfAbsent(item.blocks(), ignored -> new HashMap<>())
                        .put(property.group(1), property.group(2));
            }
        }
        for (Map<String, String> definition : definitions.values()) {
            String id = definition.get("id");
            String type = definition.get("implementationClass");
            if (id != null && type != null && type.matches("\\w+(?:\\.\\w+)*")) {
                classes.put(id, type);
            }
        }
    }

    public List<Statement> expand(GradleLayout layout, Path module, List<Statement> items) {
        List<Statement> result = new ArrayList<>();
        append(layout, module, items, new HashSet<>(), result, 0);
        return List.copyOf(result);
    }

    private void append(GradleLayout layout, Path module, List<Statement> items, Set<Path> seen,
                        List<Statement> result, int depth) {
        for (Statement item : items) {
            if (depth > 0 && result.size() >= MAX_STATEMENTS) {
                return;
            }
            result.add(item);
            String text = item.text();
            if (!text.startsWith("apply") && !text.startsWith("id")) {
                continue;
            }
            Matcher plugin = PLUGIN.matcher(text);
            if (plugin.matches() && classes.containsKey(plugin.group(1))) {
                for (String extension : plugins.computeIfAbsent(plugin.group(1), this::configurationLinks)) {
                    result.add(new Statement(item.line(), extension, false));
                }
                continue;
            }
            Matcher apply = APPLY.matcher(text);
            if (depth >= MAX_DEPTH || seen.size() >= MAX_FILES || !apply.matches()) {
                continue;
            }
            Path script = location(module, apply.group(1));
            if (script != null && seen.add(script)) {
                GradleProjectBlocks included = scripts.computeIfAbsent(script, path ->
                        new GradleProjectBlocks(read(path).orElse("")));
                append(layout, module, included.applicable(layout, module, module), seen, result, depth + 1);
            }
        }
    }

    private Path location(Path module, String value) {
        if (!value.endsWith(".gradle") && !value.endsWith(".gradle.kts")) {
            return null;
        }
        try {
            for (String prefix : List.of("$rootDir/", "${rootDir}/", "${rootProject.projectDir}/")) {
                if (value.startsWith(prefix)) {
                    return root.resolve(value.substring(prefix.length())).normalize();
                }
            }
            return value.contains("$") || value.contains(":") ? null : module.resolve(value).normalize();
        } catch (InvalidPathException unavailable) {
            return null;
        }
    }

    private List<String> configurationLinks(String plugin) {
        String name = classes.get(plugin);
        Path file = root.resolve("buildSrc/src/main/java").resolve(name.replace('.', '/') + ".java");
        return read(file).map(code -> GradleBuildPlugin.links(name, code)).orElse(List.of());
    }

    private Optional<String> read(Path file) {
        try {
            if (!file.startsWith(root) || !Files.isRegularFile(file) || !file.toRealPath().startsWith(root.toRealPath())
                    || Files.size(file) > MAX_BYTES) {
                return Optional.empty();
            }
            return GradleBuildFiles.readText(file);
        } catch (IOException | SecurityException inaccessible) {
            return Optional.empty();
        }
    }
}
