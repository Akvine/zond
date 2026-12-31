package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.Modules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Версия Spring JDBC и драйверы именно того приложения, где выполняется пакет. */
public final class JdbcBatchEnvironment {
    private static final Pattern RELEASE = Pattern.compile("(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})(?:\\.RELEASE)?");
    private static final Set<String> DRIVER_DEFAULTS = Set.of(JdbcDatabases.POSTGRES, JdbcDatabases.SQL_SERVER);
    private final Modules modules;
    private final SpringJdbcMetadataSettings settings;
    private final List<SpringVersions.Declared> boot;
    private final List<Fact<String>> urls = new ArrayList<>();
    private final List<Fact<String>> drivers = new ArrayList<>();
    private final List<Fact<SpringVersions.Version>> jdbc = new ArrayList<>();

    public record Fact<T>(Path path, T value) {
    }

    public record Metadata(boolean ignored, boolean versionKnown) {
    }

    public JdbcBatchEnvironment(ScanContext context) {
        modules = Modules.of(context.sources());
        settings = new SpringJdbcMetadataSettings(context, modules);
        boot = SpringVersions.module(context);
        for (JdbcDatabases.Url url : JdbcDatabases.urls(context)) {
            urls.add(new Fact<>(url.file(), url.kind()));
        }
        for (TextFile file : context.textFiles()) {
            if (TestPaths.isTest(file.path()) || !TextFiles.isPom(file) && !TextFiles.isGradle(file)) {
                continue;
            }
            for (BuildFiles.Dependency library : BuildFiles.dependencies(file, context)) {
                if (library.isTestOnly() || library.managed()) {
                    continue;
                }
                JdbcDatabases.driver(library).ifPresent(kind -> drivers.add(new Fact<>(file.path(), kind)));
                if (library.coordinates().equals("org.springframework:spring-jdbc")) {
                    version(library.version()).ifPresent(number -> jdbc.add(new Fact<>(file.path(), number)));
                }
            }
        }
    }

    public static JdbcBatchEnvironment of(ScanContext context) {
        return context.indexes().module(JdbcBatchEnvironment.class, () -> new JdbcBatchEnvironment(context));
    }

    public Set<String> databases(Path source) {
        Set<String> configured = applicable(urls, source);
        return configured.isEmpty() ? applicable(drivers, source) : configured;
    }

    /** При несовпадении явных версий не переносим семантику нового RowMapperResultSetExtractor на старый. */
    public boolean zeroLimitsRows(Path source) {
        Set<SpringVersions.Version> versions = applicable(jdbc, source);
        if (!versions.isEmpty()) {
            return versions.stream().allMatch(version -> version.major() >= 7);
        }
        Set<SpringVersions.Version> parents = boot.stream()
                .filter(declaration -> !modules.areSeparate(declaration.file().path(), source))
                .map(SpringVersions.Declared::version).collect(Collectors.toSet());
        return !parents.isEmpty() && parents.stream().allMatch(version -> version.major() >= 4);
    }

    public Metadata metadata(Path source) {
        Set<SpringVersions.Version> versions = applicable(jdbc, source);
        boolean explicit = !versions.isEmpty();
        if (!explicit) {
            versions = boot.stream().filter(declaration -> !modules.areSeparate(declaration.file().path(), source))
                    .map(SpringVersions.Declared::version).collect(Collectors.toSet());
        }
        boolean known = !versions.isEmpty();
        Optional<Boolean> ignore = settings.ignore(source);
        if (ignore.isPresent()) {
            return new Metadata(ignore.get(), known);
        }
        // Начиная с 6.1.2 автоматический обход getParameterType применяется лишь к определённым драйверам.
        boolean modern = known && versions.stream().allMatch(version ->
                explicit ? version.isAtLeast(6, 1, 2) : version.isAtLeast(3, 2, 1));
        return new Metadata(modern && DRIVER_DEFAULTS.containsAll(databases(source)), known);
    }

    private <T> Set<T> applicable(List<Fact<T>> facts, Path source) {
        return facts.stream().filter(fact -> !modules.areSeparate(fact.path(), source))
                .map(Fact::value).collect(Collectors.toSet());
    }

    private Optional<SpringVersions.Version> version(String value) {
        if (value == null) {
            return Optional.empty();
        }
        Matcher number = RELEASE.matcher(value);
        if (!number.matches()) {
            return Optional.empty();
        }
        return Optional.of(new SpringVersions.Version(Integer.parseInt(number.group(1)),
                Integer.parseInt(number.group(2)), Integer.parseInt(number.group(3))));
    }
}
