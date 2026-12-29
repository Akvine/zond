package ru.akvine.zond.loaders;

import ru.akvine.zond.loaders.MavenClasspathResolver.Dependency;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Индекс объявленных Maven-модулей. Одного совпадения имени POM в соседней папке для импорта недостаточно. */
public final class MavenReactor {
    public record Coordinate(String group, String artifact, String version) {
        public boolean complete() {
            return !group.isBlank() && !artifact.isBlank() && !version.isBlank()
                    && !group.contains("$") && !artifact.contains("$") && !version.contains("$");
        }
    }

    private final Map<Path, Optional<XmlElement>> roots = new HashMap<>();
    private final Map<Path, Path> assemblies = new HashMap<>();
    private final Map<Path, Map<Coordinate, Optional<Path>>> catalogs = new HashMap<>();
    private final Map<String, String> overrides;

    public MavenReactor(Set<Path> projects, Map<String, String> overrides) {
        this.overrides = overrides;
        if (projects.size() < 2) {
            return;
        }
        Map<Path, List<Path>> neighbors = new HashMap<>();
        Map<Path, Coordinate> candidates = new HashMap<>();
        for (Path file : projects) {
            Optional<XmlElement> root = read(file);
            roots.put(file, root);
            root.ifPresent(project -> register(file, project, projects, neighbors, candidates));
        }
        for (Path start : neighbors.keySet()) {
            if (!assemblies.containsKey(start)) {
                connect(start, neighbors);
            }
        }
        candidates.forEach((file, coordinate) -> {
            Path assembly = assemblies.get(file);
            if (assembly != null) {
                catalogs.computeIfAbsent(assembly, ignored -> new HashMap<>())
                        .merge(coordinate, Optional.of(file), (left, right) -> Optional.empty());
            }
        });
    }

    public Map<String, String> overrides() {
        return overrides;
    }

    public Optional<XmlElement> take(Path file) {
        Optional<XmlElement> root = roots.remove(file);
        return root == null ? read(file) : root;
    }

    public static Optional<XmlElement> read(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            return XmlParser.parse(Files.readAllLines(file, StandardCharsets.UTF_8))
                    .filter(project -> project.name().equals("project"));
        } catch (IOException | RuntimeException exception) {
            return Optional.empty();
        }
    }

    public void register(Path file, XmlElement project, Set<Path> projects, Map<Path, List<Path>> neighbors,
                         Map<Path, Coordinate> candidates) {
        if (!"pom".equals(project.childText("packaging"))) {
            return;
        }
        Map<String, String> properties = new HashMap<>();
        MavenExpressions.addProperties(project, properties);
        List<XmlElement> profiles = MavenExpressions.activeDefaults(project);
        profiles.forEach(profile -> MavenExpressions.addProperties(profile, properties));
        properties.putAll(overrides);
        Coordinate coordinate = new Coordinate(inherited(project, "groupId", properties),
                MavenExpressions.resolve(project.childText("artifactId"), properties), inherited(project, "version", properties));
        if (coordinate.complete()) {
            candidates.put(file, coordinate);
        }
        addModules(file, project, properties, projects, neighbors);
        for (XmlElement profile : profiles) {
            addModules(file, profile, properties, projects, neighbors);
        }
    }

    public String inherited(XmlElement project, String name, Map<String, String> properties) {
        String declared = project.childText(name);
        if (declared.isBlank()) {
            declared = project.child("parent").map(parent -> parent.childText(name)).orElse("");
        }
        return MavenExpressions.resolve(declared, properties);
    }

    public void addModules(Path file, XmlElement owner, Map<String, String> properties, Set<Path> projects,
                           Map<Path, List<Path>> neighbors) {
        for (XmlElement block : owner.children("modules")) {
            for (XmlElement module : block.children("module")) {
                String relative = MavenExpressions.resolve(module.text(), properties);
                if (relative.isBlank() || relative.contains("$")) {
                    continue;
                }
                try {
                    Path target = file.resolveSibling(relative).normalize();
                    if (!projects.contains(target)) {
                        target = target.resolve("pom.xml");
                    }
                    if (projects.contains(target) && !file.equals(target)) {
                        neighbors.computeIfAbsent(file, ignored -> new ArrayList<>()).add(target);
                        neighbors.computeIfAbsent(target, ignored -> new ArrayList<>()).add(file);
                    }
                } catch (InvalidPathException invalid) {
                    // Неразрешённый путь не должен мешать остальным модулям.
                }
            }
        }
    }

    public void connect(Path start, Map<Path, List<Path>> neighbors) {
        ArrayDeque<Path> pending = new ArrayDeque<>();
        assemblies.put(start, start);
        pending.add(start);
        while (!pending.isEmpty()) {
            Path current = pending.removeFirst();
            for (Path neighbor : neighbors.get(current)) {
                if (assemblies.putIfAbsent(neighbor, start) == null) {
                    pending.add(neighbor);
                }
            }
        }
    }

    public Optional<Path> find(Path owner, Dependency bom) {
        Path assembly = assemblies.get(owner);
        if (assembly == null || !bom.classifier().isEmpty()) {
            return Optional.empty();
        }
        Coordinate key = new Coordinate(bom.group(), bom.artifact(), bom.version());
        return catalogs.getOrDefault(assembly, Map.of()).getOrDefault(key, Optional.empty())
                .filter(file -> !file.equals(owner));
    }
}
