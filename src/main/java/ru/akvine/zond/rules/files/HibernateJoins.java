package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.Modules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Hibernate 6 может удалить неиспользуемое соединение к одной записи ещё до отправки SQL в БД. */
public final class HibernateJoins {
    private static final Set<String> CORE = Set.of("org.hibernate:hibernate-core",
            "org.hibernate:hibernate-core-jakarta", "org.hibernate.orm:hibernate-core");
    private static final Pattern RELEASE = Pattern.compile("([56])\\.\\d+\\.\\d+(?:\\.Final)?");
    private final Modules modules;
    private final List<Dependency> explicit = new ArrayList<>();
    private final List<Dependency> starters = new ArrayList<>();
    private final List<Dependency> springData = new ArrayList<>();
    private final List<SpringVersions.Declared> boot;

    public enum Version {
        UNKNOWN, FIVE, SIX
    }

    public record Dependency(Path file, Version version) {
    }

    public static HibernateJoins of(ScanContext context) {
        return context.indexes().module(HibernateJoins.class, () -> new HibernateJoins(context));
    }

    public HibernateJoins(ScanContext context) {
        this.modules = Modules.of(context.sources());
        this.boot = SpringVersions.module(context);
        for (TextFile file : context.textFiles()) {
            if (TestPaths.isTest(file.path()) || !TextFiles.isPom(file) && !TextFiles.isGradle(file)) {
                continue;
            }
            for (BuildFiles.Dependency library : BuildFiles.dependencies(file, context)) {
                if (library.isTestOnly() || library.managed()) {
                    continue;
                }
                if (CORE.contains(library.coordinates())) {
                    explicit.add(new Dependency(file.path(), parse(library.version())));
                } else if (library.coordinates().equals("org.springframework.data:spring-data-jpa")) {
                    springData.add(new Dependency(file.path(), starter(library.version())));
                } else if (library.coordinates().equals("org.springframework.boot:spring-boot-starter-data-jpa")) {
                    starters.add(new Dependency(file.path(), starter(library.version())));
                }
            }
        }
    }

    public static Version parse(String value) {
        Matcher matcher = RELEASE.matcher(value == null ? "" : value);
        if (!matcher.matches()) {
            return Version.UNKNOWN;
        }
        return matcher.group(1).equals("6") ? Version.SIX : Version.FIVE;
    }

    public static Version starter(String version) {
        if (version == null) {
            return Version.UNKNOWN;
        }
        return version.startsWith("3.") ? Version.SIX : version.startsWith("2.") ? Version.FIVE : Version.UNKNOWN;
    }

    public Version version(Path source) {
        Set<Version> found = applicable(source, explicit);
        return found.isEmpty() ? managed(source) : unique(found);
    }

    /** Старый генератор Spring Data JPA 2 сохраняет FETCH даже при формировании count(alias). */
    public boolean retainsFetch(Path source) {
        Set<Version> declared = applicable(source, springData);
        Version expected = declared.isEmpty() || declared.equals(Set.of(Version.UNKNOWN))
                ? managed(source) : unique(declared);
        return expected == Version.FIVE && version(source) != Version.SIX;
    }

    public Version managed(Path source) {
        Set<Version> found = applicable(source, starters);
        if (!found.isEmpty()) {
            found.remove(Version.UNKNOWN);
            for (SpringVersions.Declared declaration : boot) {
                if (!modules.areSeparate(declaration.file().path(), source)) {
                    found.add(starter(declaration.version().major() + "."));
                }
            }
        }
        return unique(found);
    }

    public static Version unique(Set<Version> found) {
        return found.size() == 1 ? found.iterator().next() : Version.UNKNOWN;
    }

    public Set<Version> applicable(Path source, List<Dependency> dependencies) {
        Set<Version> found = new HashSet<>();
        for (Dependency dependency : dependencies) {
            if (!modules.areSeparate(dependency.file(), source)) {
                found.add(dependency.version());
            }
        }
        return found;
    }
}
