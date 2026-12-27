package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;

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
import java.util.concurrent.ConcurrentHashMap;

/** В область поиска входят только POM из переданного снимка проекта. Файлы вне снимка не открываются. */
public final class MavenPoms {
    private static final int MAX_PARENTS = 32;
    private static final String PARENT = "parent";
    private static final String GROUP = "groupId";
    private static final String ARTIFACT = "artifactId";
    private static final String VERSION = "version";

    private final Map<Path, TextFile> files = new LinkedHashMap<>();
    private final Map<Path, Optional<XmlElement>> roots = new ConcurrentHashMap<>();
    private final Map<Path, Optional<Model>> models = new ConcurrentHashMap<>();

    public MavenPoms(List<TextFile> input) {
        for (TextFile file : input) {
            if (TextFiles.isPom(file)) {
                files.putIfAbsent(absolute(file), file);
            }
        }
    }

    public static MavenPoms of(ScanContext context) {
        return context.indexes().project(MavenPoms.class, () -> new MavenPoms(context.folderFiles()));
    }

    public Optional<XmlElement> root(TextFile file) {
        return roots.computeIfAbsent(absolute(file), ignored -> XmlParser.parse(file.lines())
                .filter(root -> root.name().equals("project")));
    }

    public Optional<Model> model(TextFile file) {
        return models.computeIfAbsent(absolute(file), ignored -> root(file).map(project -> build(file, project)));
    }

    public record Model(XmlElement root, Map<String, String> properties, boolean differentParent,
                        List<XmlElement> lineage) {
        public Model(XmlElement root, Map<String, String> properties, boolean differentParent) {
            this(root, properties, differentParent, List.of(root));
        }

        public Model {
            lineage = List.copyOf(lineage);
        }

        public String resolve(String value) {
            return MavenExpressions.resolve(value, properties);
        }

        public String coordinate(String key) {
            return resolve(properties.getOrDefault("project." + key, ""));
        }

        public Map<String, String> forProfile(XmlElement profile) {
            if (profile.child("properties").isEmpty()) {
                return properties;
            }
            Map<String, String> result = new HashMap<>(properties);
            MavenExpressions.addProperties(profile, result);
            return result;
        }
    }

    public Set<String> ownModules() {
        Set<String> modules = new HashSet<>();
        for (TextFile file : files.values()) {
            model(file).ifPresent(model -> modules.add(model.coordinate(GROUP) + ":" + model.coordinate(ARTIFACT)));
        }
        return Set.copyOf(modules);
    }

    private Model build(TextFile file, XmlElement project) {
        List<XmlElement> chain = new ArrayList<>();
        chain.add(project);
        Set<Path> seen = new HashSet<>();
        seen.add(absolute(file));
        TextFile current = file;
        boolean differentParent = false;
        while (chain.size() <= MAX_PARENTS) {
            XmlElement declared = chain.getLast().child(PARENT).orElse(null);
            if (declared == null) {
                break;
            }
            TextFile candidate = localParent(current, declared).orElse(null);
            if (candidate == null || !seen.add(absolute(candidate))) {
                break;
            }
            XmlElement parent = root(candidate).orElse(null);
            if (parent == null) {
                break;
            }
            if (different(declared, parent, GROUP) || different(declared, parent, ARTIFACT)) {
                differentParent = chain.size() == 1;
                break;
            }
            if (different(declared, parent, VERSION)) {
                break;
            }
            chain.add(parent);
            current = candidate;
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (XmlElement source : chain.reversed()) {
            MavenExpressions.addProperties(source, values);
            MavenExpressions.activeDefaults(source).forEach(profile -> MavenExpressions.addProperties(profile, values));
        }
        for (String key : List.of(GROUP, ARTIFACT, VERSION)) {
            String coordinate = inherited(project, key);
            for (String prefix : List.of("project.", "pom.", "")) {
                values.put(prefix + key, coordinate);
            }
            values.put("project.parent." + key, project.child(PARENT).map(p -> p.childText(key)).orElse(""));
        }
        return new Model(project, Map.copyOf(values), differentParent, chain);
    }

    private boolean different(XmlElement declaration, XmlElement parent, String key) {
        String expected = declaration.childText(key);
        String actual = inherited(parent, key);
        return !expected.isBlank() && !actual.isBlank() && !expected.equals(actual)
                && !expected.contains("$") && !actual.contains("$");
    }

    private String inherited(XmlElement project, String key) {
        String value = project.childText(key);
        if (!value.isEmpty() || key.equals(ARTIFACT)) {
            return value;
        }
        return project.child(PARENT).map(parent -> parent.childText(key)).orElse("");
    }

    private Optional<TextFile> localParent(TextFile file, XmlElement parent) {
        String relative = parent.child("relativePath").map(XmlElement::text).orElse("../pom.xml");
        if (relative.isBlank()) {
            return Optional.empty();
        }
        try {
            Path target = absolute(file).resolveSibling(relative).normalize();
            TextFile exact = files.get(target);
            return Optional.ofNullable(exact != null ? exact : files.get(target.resolve("pom.xml")));
        } catch (InvalidPathException invalid) {
            return Optional.empty();
        }
    }

    private Path absolute(TextFile file) {
        return file.path().toAbsolutePath().normalize();
    }
}
