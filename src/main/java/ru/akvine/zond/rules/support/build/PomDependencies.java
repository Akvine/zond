package ru.akvine.zond.rules.support.build;

import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.MavenPoms;
import ru.akvine.zond.rules.files.BuildFiles.Dependency;
import ru.akvine.zond.rules.support.FileFindings;
import ru.akvine.zond.rules.support.build.MavenChecks.Kind;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Правила для зависимостей проекта. Секцию управления версиями рассматриваем отдельно от фактического classpath. */
public final class PomDependencies {
    private static final Pattern WINDOWS_ABSOLUTE = Pattern.compile("[A-Za-z]:[\\\\/].*");
    private static final Set<String> SCOPES = Set.of("compile", "provided", "runtime", "test", "system");
    private final Path file;
    private final FileFindings<Kind> findings;
    private final MavenPoms.Model model;
    private final Set<Managed> versions = new HashSet<>();
    private boolean external;

    public record Managed(String group, String artifact, String type, String classifier) {
        public static Managed of(Dependency dependency) {
            return new Managed(dependency.group(), dependency.artifact(),
                    dependency.variant().type(), dependency.variant().classifier());
        }
    }

    public PomDependencies(Path file, FileFindings<Kind> findings, MavenPoms.Model model) {
        this.file = file;
        this.findings = findings;
        this.model = model;
        external = model.root().child("parent").isPresent();
        index(model.root(), model.properties());
        // Не утверждаем, что версия отсутствует, когда она может прийти из активируемого профиля.
        for (XmlElement block : model.root().children("profiles")) {
            for (XmlElement profile : block.children("profile")) {
                if (profile.child("dependencyManagement").isPresent()) {
                    index(profile, model.forProfile(profile));
                }
            }
        }
    }

    private void index(XmlElement owner, Map<String, String> properties) {
        for (XmlElement management : owner.children("dependencyManagement")) {
            for (XmlElement block : management.children("dependencies")) {
                for (XmlElement element : block.children("dependency")) {
                    Dependency entry = BuildFiles.dependency(element, true, "", properties);
                    if (entry.scope().equals("import") && entry.variant().type().equals("pom")
                            || entry.coordinates().contains("$") || entry.scope().contains("$")) {
                        external = true;
                    } else if (!entry.version().isBlank()) {
                        versions.add(Managed.of(entry));
                    }
                }
            }
        }
    }

    public void check(XmlElement owner, Map<String, String> properties) {
        for (XmlElement block : owner.children("dependencies")) {
            inspect(block, false, properties);
        }
        for (XmlElement management : owner.children("dependencyManagement")) {
            for (XmlElement block : management.children("dependencies")) {
                inspect(block, true, properties);
            }
        }
    }

    private void inspect(XmlElement block, boolean managed, Map<String, String> properties) {
        for (XmlElement item : block.children("dependency")) {
            Dependency entry = BuildFiles.dependency(item, managed, "", properties);
            String scope = entry.scope();
            if (!scope.contains("$") && !SCOPES.contains(scope) && !(managed && scope.equals("import"))) {
                findings.add(Kind.SCOPE, file, item.child("scope").orElse(item), scope.equals("import")
                        ? "Импорт BOM действует внутри dependencyManagement"
                        : "Проверьте scope зависимости. Maven различает регистр значений");
            }
            String type = entry.variant().type();
            if (scope.equals("import") && !type.equals("pom") && !type.contains("$")) {
                findings.add(Kind.IMPORT, file, item, "Укажите type со значением pom для импорта BOM");
            }
            String optional = MavenExpressions.resolve(item.childText("optional"), properties);
            if (!optional.isEmpty() && !optional.contains("$") && !optional.equalsIgnoreCase("true")
                    && !optional.equalsIgnoreCase("false")) {
                findings.add(Kind.OPTIONAL, file, item.child("optional").orElse(item),
                        "Используйте true или false для признака optional");
            }
            systemPath(item, entry, properties);
            coordinates(item, entry);
        }
    }

    private void systemPath(XmlElement item, Dependency entry, Map<String, String> properties) {
        String scope = entry.scope();
        String path = MavenExpressions.resolve(item.childText("systemPath"), properties);
        if (MavenExpressions.unresolved(scope)) {
            return;
        }
        boolean system = scope.equals("system");
        boolean absolute = path.startsWith("/") || path.startsWith("\\\\") || WINDOWS_ABSOLUTE.matcher(path).matches();
        if (system && !absolute && !MavenExpressions.unresolved(path) || !system && !path.isBlank()) {
            findings.add(Kind.SYSTEM, file, item.child("systemPath").orElse(item), system
                    ? "Для scope system задайте абсолютный systemPath либо используйте обычную зависимость"
                    : "Удалите systemPath у зависимости с областью действия, отличной от system");
        }
    }

    private void coordinates(XmlElement item, Dependency entry) {
        if (MavenChecks.invalidId(entry.group()) || MavenChecks.invalidId(entry.artifact())) {
            findings.add(Kind.COORDINATES, file, item, "Проверьте groupId и artifactId зависимости");
            return;
        }
        if (entry.managed()) {
            return;
        }
        if (entry.version().isBlank()) {
            if (!external && !versions.contains(Managed.of(entry)) && !entry.coordinates().contains("$")
                    && !entry.variant().type().contains("$") && !entry.variant().classifier().contains("$")) {
                findings.add(Kind.VERSION, file, item, "Укажите версию зависимости или добавьте её в"
                        + " dependencyManagement с совпадающими groupId, artifactId, type и classifier");
            }
        } else if (entry.variant().classifier().isBlank() && !entry.version().contains("$")
                && !entry.coordinates().contains("$") && entry.group().equals(model.coordinate("groupId"))
                && entry.artifact().equals(model.coordinate("artifactId"))
                && entry.version().equals(model.coordinate("version"))) {
            findings.add(Kind.SELF, file, item, "У зависимости без classifier совпадают группа, имя и версия проекта");
        }
    }
}
