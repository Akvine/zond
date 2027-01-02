package ru.akvine.zond.loaders;

import ru.akvine.zond.parsers.GradleScript;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Границы сборок и явно подключённые локальные проекты. Скрипты Gradle не выполняются. */
public final class GradleLayout {
    public static final Set<String> SETTINGS = Set.of("settings.gradle", "settings.gradle.kts");
    private static final Pattern INCLUDE = Pattern.compile("(?m)^\\h*include\\h*\\(?\\h*([^\\r\\n)]*)");
    private static final Pattern BUILD = Pattern.compile("(?m)^\\h*includeBuild\\h*\\(?\\h*['\"]([\\w./-]+)['\"]");
    private static final Pattern NAME = Pattern.compile("['\"]:?(\\w[\\w.:-]*)['\"]");
    private static final Pattern MODULE_NAME = Pattern.compile(
            "(?m)^\\h*rootProject\\.name\\h*=\\h*['\"]([\\w.-]+)['\"]");
    private static final Pattern GROUP = Pattern.compile("(?m)^\\h*group\\h*=\\h*['\"]([\\w.-]+)['\"]");

    private static final Pattern DIRECTORY = Pattern.compile(
            "(?m)^project\\s*\\(\\s*['\"]:?([\\w.:-]+)['\"]\\s*\\)\\.projectDir\\s*=\\s*"
                    + "(?:file\\s*\\(|(?:new\\s+)?File\\s*\\(\\s*(?:rootDir|settingsDir)\\s*,|"
                    + "(?:rootDir|settingsDir)\\.resolve\\s*\\()\\s*['\"]([\\w./ -]+)['\"]\\s*\\)");
    private static final Pattern ACCESSOR_PART = Pattern.compile("[-_]([\\w])");

    private final Map<Path, Map<String, Path>> projects = new HashMap<>();
    private final Map<Path, Map<String, List<Path>>> accessors = new HashMap<>();
    private final Map<Path, Path> owners = new HashMap<>();
    private final Map<Path, List<Path>> included = new HashMap<>();
    private final Map<Path, String> names = new HashMap<>();
    private final Map<Path, Map<String, Path>> published = new HashMap<>();
    private final Map<Path, String> scripts = new LinkedHashMap<>();
    private final Map<Path, GradleProjectBlocks> blocks = new HashMap<>();
    private final Map<Path, List<GradleScript.Statement>> declarations = new HashMap<>();
    private final Map<Path, GradleAppliedScripts> applied = new HashMap<>();
    private final Path directory;

    public GradleLayout(Path directory, List<Path> files) {
        this.directory = directory;
        for (Path path : files) {
            String text = GradleBuildFiles.readText(path).orElse("");
            if (SETTINGS.contains(path.getFileName().toString())) {
                settings(path.getParent(), GradleScript.declarations(text));
            } else {
                scripts.put(path.getParent(), text);
            }
        }
        // У подпроекта с исходниками могут быть только общие настройки в корневом файле.
        for (Path module : owners.keySet()) {
            if (!scripts.containsKey(module) && Files.isDirectory(module.resolve("src"))) {
                scripts.put(module, "");
            }
        }
        for (Path module : scripts.keySet()) {
            Path root = root(module);
            String group = value(GROUP, scripts.get(module), value(GROUP, scripts.getOrDefault(root, ""), ""));
            if (!group.isEmpty()) {
                String name = names.getOrDefault(module, module.getFileName().toString());
                published.computeIfAbsent(root, ignored -> new HashMap<>()).put(group + ":" + name, module);
            }
        }
    }

    public void settings(Path root, String text) {
        owners.putIfAbsent(root, root);
        names.put(root, value(MODULE_NAME, text, root.getFileName().toString()));
        Matcher build = BUILD.matcher(text);
        while (build.find()) {
            Path target = root.resolve(build.group(1)).normalize();
            if (target.startsWith(directory)) {
                included.computeIfAbsent(root, ignored -> new ArrayList<>()).add(target);
            }
        }
        Map<String, String> locations = new HashMap<>();
        Matcher override = DIRECTORY.matcher(text);
        while (override.find()) {
            locations.put(override.group(1), override.group(2));
        }
        Map<String, Path> children = projects.computeIfAbsent(root, ignored -> new HashMap<>());
        Matcher include = INCLUDE.matcher(text);
        while (include.find()) {
            if (include.group(1).startsWith("Build")) {
                continue;
            }
            Matcher name = NAME.matcher(include.group(1));
            while (name.find()) {
                String id = name.group(1);
                Path target = root.resolve(locations.getOrDefault(id, id.replace(':', '/'))).normalize();
                if (!target.startsWith(directory) || Files.isSymbolicLink(target)) {
                    continue;
                }
                children.put(id, target);
                String accessor = ACCESSOR_PART.matcher(id.replace(':', '.'))
                        .replaceAll(part -> part.group(1).toUpperCase(java.util.Locale.ROOT));
                accessors.computeIfAbsent(root, ignored -> new HashMap<>())
                        .computeIfAbsent(accessor, ignored -> new ArrayList<>()).add(target);
                names.putIfAbsent(target, id.substring(id.lastIndexOf(':') + 1));
                owners.put(target, root);
                if (text.contains("buildFileName") && text.contains(".name}.gradle")) {
                    Path script = target.resolve(target.getFileName() + ".gradle");
                    if (Files.isRegularFile(script) && !Files.isSymbolicLink(script)) {
                        GradleBuildFiles.readText(script).ifPresent(value -> scripts.put(target, value));
                    }
                }
            }
        }
    }

    public static String value(Pattern pattern, String text, String fallback) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : fallback;
    }

    public Map<Path, String> scripts() {
        return scripts;
    }

    public String nameOf(Path module) {
        return names.getOrDefault(module, module.getFileName().toString());
    }

    /** Родительские блоки применимы только внутри сборки, в которой объявлен модуль. */
    public List<GradleScript.Statement> declarations(Path module) {
        return declarations.computeIfAbsent(module, this::readDeclarations);
    }

    public List<GradleScript.Statement> readDeclarations(Path module) {
        List<GradleScript.Statement> items = new ArrayList<>();
        Path owner = owners.get(module);
        if (owner != null && !owner.equals(module)) {
            items.addAll(blocks(owner).applicable(this, owner, module));
        }
        items.addAll(blocks(module).applicable(this, module, module));
        return applied.computeIfAbsent(root(module), GradleAppliedScripts::new).expand(this, module, items);
    }

    public GradleProjectBlocks blocks(Path owner) {
        return blocks.computeIfAbsent(owner, file -> new GradleProjectBlocks(scripts.getOrDefault(file, "")));
    }

    public Path root(Path module) {
        return owners.getOrDefault(module, directory);
    }

    /** Общие настройки применяем только к проектам, явно перечисленным в settings.gradle. */
    public String parentScript(Path module) {
        Path build = owners.get(module);
        if (build == null || build.equals(module)) {
            return "";
        }
        return scripts.getOrDefault(build, "");
    }

    /** При совпадении имён accessors нельзя произвольно выбирать один из подпроектов. */
    public Path accessor(Path module, String name) {
        List<Path> targets = accessors.getOrDefault(root(module), Map.of()).getOrDefault(name, List.of());
        return targets.size() == 1 ? targets.getFirst() : null;
    }

    public Path project(Path module, String name) {
        Path build = root(module);
        Map<String, Path> children = projects.get(build);
        if (children != null) {
            return children.get(name);
        }
        Path target = build.resolve(name.replace(':', '/')).normalize();
        return target.startsWith(build) ? target : null;
    }

    public Path included(Path module, GradleBuildFiles.Coordinate dependency) {
        String key = dependency.group() + ":" + dependency.artifact();
        Path match = null;
        for (Path build : included.getOrDefault(root(module), List.of())) {
            Path candidate = published.getOrDefault(build, Map.of()).get(key);
            if (candidate == null) {
                continue;
            }
            if (match != null && !match.equals(candidate)) {
                return null;
            }
            match = candidate;
        }
        return match;
    }
}
