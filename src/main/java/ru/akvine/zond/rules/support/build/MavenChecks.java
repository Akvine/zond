package ru.akvine.zond.rules.support.build;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.files.MavenPoms;
import ru.akvine.zond.rules.files.TextFiles;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Общая валидация локальных POM. Один проход порождает отдельные, независимо отключаемые правила. */
public final class MavenChecks {
    public enum Kind {
        SCOPE, IMPORT, SYSTEM, OPTIONAL, VERSION, SELF, PLUGIN, EXECUTION, REPOSITORY, PROFILE, MODULE,
        PACKAGING, COORDINATES, MODEL, CYCLE, PARENT, UNPINNED
    }

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]+");
    private static final String PARENT = "parent";
    private final FileFindings<Kind> findings = new FileFindings<>(Kind.class);

    private MavenChecks(ScanContext context) {
        MavenPoms poms = MavenPoms.of(context);
        for (TextFile file : context.textFiles()) {
            if (TextFiles.isPom(file)) {
                poms.model(file).ifPresent(model -> project(file.path(), model));
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        ScanContext context = scan.context();
        MavenChecks checks = context.indexes().module(MavenChecks.class, () -> new MavenChecks(context));
        checks.findings.report(scan, kind);
    }

    private void project(Path file, MavenPoms.Model model) {
        XmlElement root = model.root();
        String version = root.childText("modelVersion");
        boolean described = root.child("modelVersion").isPresent() || !root.childText("artifactId").isEmpty();
        // У Maven 4 с моделью 4.1.0 появились другие правила наследования координат и новый блок subprojects.
        if (version.equals("4.1.0")) {
            return;
        }
        if (described && !version.equals("4.0.0") && !MavenExpressions.unresolved(version)) {
            findings.add(Kind.MODEL, file, root.child("modelVersion").orElse(root),
                    "Для Maven 3 требуется modelVersion со значением 4.0.0");
        }
        if (described) {
            coordinates(file, model);
        }
        if (model.differentParent()) {
            findings.add(Kind.PARENT, file, root.child(PARENT).orElse(root),
                    "По relativePath найден POM с другими groupId или artifactId."
                            + " Исправьте путь или укажите пустой relativePath для поиска только в репозитории");
        }
        PomDependencies dependencies = new PomDependencies(file, findings, model);
        PomStructure structure = new PomStructure(file, findings, model);
        section(file, root, model.properties(), dependencies, structure);
        Set<String> profiles = new HashSet<>();
        for (XmlElement list : root.children("profiles")) {
            for (XmlElement profile : list.children("profile")) {
                String id = profile.child("id").map(XmlElement::text).orElse("default");
                if (!profiles.add(id)) {
                    findings.add(Kind.PROFILE, file, profile,
                            "Повтор id профиля. При отсутствии id Maven использует имя default");
                }
                section(file, profile, model.forProfile(profile), dependencies, structure);
            }
        }
    }

    private void section(Path file, XmlElement section, Map<String, String> properties,
                         PomDependencies dependencies, PomStructure structure) {
        section.child("properties").ifPresent(block -> cycles(file, block, properties));
        structure.check(section, properties);
        dependencies.check(section, properties);
    }

    private void cycles(Path file, XmlElement block, Map<String, String> properties) {
        Map<String, String> values = new LinkedHashMap<>();
        for (XmlElement property : block.children()) {
            values.put(property.name(), properties.getOrDefault(property.name(), property.text()));
        }
        MavenExpressions.cycle(values).ifPresent(cycle -> {
            String name = cycle.getFirst();
            String chain = String.join(" → ", cycle.stream().limit(8).toList());
            String suffix = cycle.size() > 8 ? " → …" : " → " + name;
            findings.add(Kind.CYCLE, file, block.child(name).orElse(block),
                    "Циклическая подстановка " + chain + suffix + ". Разорвите ссылку между свойствами");
        });
    }

    private void coordinates(Path file, MavenPoms.Model model) {
        XmlElement root = model.root();
        for (String key : List.of("artifactId", "groupId", "version")) {
            String value = model.coordinate(key);
            if (value.isBlank() || !key.equals("version") && invalidId(value)) {
                findings.add(Kind.COORDINATES, file, root.child(key).orElse(root),
                        "Проверьте " + key + " проекта с учётом наследования от parent");
            }
        }
        root.child(PARENT).ifPresent(parent -> {
            for (String key : List.of("artifactId", "groupId", "version")) {
                if (parent.childText(key).isBlank()) {
                    findings.add(Kind.COORDINATES, file, parent, "В parent отсутствует " + key);
                }
            }
        });
    }

    public static boolean invalidId(String value) {
        return !MavenExpressions.unresolved(value) && !IDENTIFIER.matcher(value).matches();
    }
}
