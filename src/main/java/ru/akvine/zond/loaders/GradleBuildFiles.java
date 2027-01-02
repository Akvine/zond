package ru.akvine.zond.loaders;

import ru.akvine.zond.parsers.GradleLibrary;
import ru.akvine.zond.parsers.GradleScript;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ru.akvine.zond.parsers.GradleScript.substitute;

/**
 * Зависимости проекта Gradle без запуска самого Gradle: координаты из build.gradle и build.gradle.kts, каталога
 * версий gradle/libs.versions.toml и свойств gradle.properties.
 * <p>
 * Понимаются записи 'group:name:version', group: 'g', name: 'n', version: 'v', ссылки libs.spring.boot.web на
 * каталог версий, версии из свойств ($springVersion, ${springVersion}) и BOM: platform('g:n:v') и плагин
 * org.springframework.boot с версией. Тестовые конфигурации доступны отдельно от основного кода. Скрипты
 * Gradle - это код, и все его возможности здесь не повторить: для разрешения типов хватает и такого разбора
 */
final class GradleBuildFiles {
    private static final Pattern LINE_COMMENT = Pattern.compile("#.*");
    private static final Pattern OUTER_QUOTES = Pattern.compile("^\"|\"$");
    private static final Pattern ALIAS_SEPARATOR = Pattern.compile("[-_]");
    private static final String PROPERTIES_FILE = "gradle.properties";
    private static final Path CATALOG = Path.of("gradle", "libs.versions.toml");

    // Конфигурации, которые попадают в код приложения
    private static final String CONFIGURATIONS =
            "(?:implementation|api|compile|compileOnly|compileOnlyApi|provided|providedCompile)";
    private static final Pattern TEST_CONFIGURATION = Pattern.compile(
            "(?m)^\\h*test(Implementation|CompileOnly|Compile|Api)\\b");
    private static final Pattern MAP_FIELD = Pattern.compile("^\\h*\\w+\\h*[:=]");
    private static final Set<String> EXPORTED = Set.of("api", "compile", "compileOnlyApi");
    private static final Pattern PROJECT = Pattern.compile(
            "(?m)^\\h*(" + CONFIGURATIONS + ")\\h*\\(?\\h*(testFixtures\\h*\\(\\h*)?"
                    + "(?:project\\h*\\(?\\h*(?:path\\h*[:=]\\h*)?['\"]:?([\\w.-]+(?::[\\w.-]+)*)['\"]"
                    + "|projects\\.([\\w.]+)\\h*(?=\\)|$))");
    private static final Pattern FIXTURE_CONFIGURATION = Pattern.compile(
            "^testFixtures(Api|Implementation|CompileOnlyApi|CompileOnly)\\b");
    private static final Pattern CLASSPATH = Pattern.compile("^" + CONFIGURATIONS + "\\b");
    private static final Pattern CATALOG_NOTATION = Pattern.compile(
            "(?m)^\\s*" + CONFIGURATIONS + "\\s*\\(?\\s*(?:platform\\(|enforcedPlatform\\()?\\s*libs\\.([\\w.]+)");
    private static final Pattern PLATFORM = Pattern.compile(
            "(?:platform|enforcedPlatform|mavenBom)\\s*\\(?\\s*['\"]([^'\"\\s:]+):([^'\"\\s:]+):([^'\"\\s:]+)['\"]");
    private static final Pattern SPRING_BOOT_PLUGIN = Pattern.compile(
            "id\\s*\\(?\\s*['\"]org\\.springframework\\.boot['\"]\\s*\\)?\\s*version\\s*\\(?\\s*['\"]([^'\"]+)['\"]");
    private static final String SPRING_BOOT_GROUP = "org.springframework.boot";
    private static final String SPRING_BOOT_BOM = "spring-boot-dependencies";

    /**
     * @param group     группа
     * @param artifact  имя артефакта
     * @param version   версия либо пустая строка, если ее задает BOM
     */
    public record Coordinate(String group, String artifact, String version, String classifier, String extension) {
        public Coordinate(String group, String artifact, String version) {
            this(group, artifact, version, "", "");
        }
    }

    /**
     * @param dependencies зависимости кода приложения
     * @param platforms    BOM, которые задают версии
     */
    public record Declared(List<Coordinate> dependencies, List<Coordinate> platforms, Set<Coordinate> exported) {
        public Declared(List<Coordinate> dependencies, List<Coordinate> platforms) {
            this(dependencies, platforms, Set.of());
        }

        public boolean isEmpty() {
            return dependencies.isEmpty() && platforms.isEmpty();
        }
    }

    private GradleBuildFiles() {
    }

    public record Locks(Map<String, String> compile, Map<String, String> testCompile,
                        Map<String, String> fixtureCompile) {
        public static final Locks EMPTY = new Locks(Map.of(), Map.of(), Map.of());
    }

    public record ProjectEdge(Path target, String scope) {}

    public record Module(Declared libraries, Declared tests, List<ProjectEdge> projects, Locks locks,
                         GradlePlatforms mainVersions, GradlePlatforms testVersions) {
        public Locks selectedVersions(MavenClasspathResolver resolver) {
            Map<String, String> main = mainVersions.forced(resolver);
            Map<String, String> tests = testVersions.forced(resolver);
            if (main.isEmpty() && tests.isEmpty()) {
                return locks;
            }
            Map<String, String> compile = new HashMap<>(main);
            compile.putAll(locks.compile());
            Map<String, String> test = new HashMap<>(main);
            test.putAll(tests);
            test.putAll(locks.testCompile());
            return new Locks(Map.copyOf(compile), Map.copyOf(test), locks.fixtureCompile());
        }
    }

    public record Scripts(String production, String tests) {}

    /** Свойства и каталог корня доступны дочерним проектам. Одноимённые свойства соседей не смешиваются. */
    public static Map<Path, Module> modules(Path root) {
        return modules(BuildDescriptors.find(root));
    }

    public static Map<String, String> variables(GradleLayout layout, Path module) {
        Path build = layout.root(module);
        Map<String, String> result = new HashMap<>();
        readProperties(module.resolve(PROPERTIES_FILE), result);
        readVariables(layout.scripts().getOrDefault(module, ""), result);
        if (!module.equals(build)) {
            readProperties(build.resolve(PROPERTIES_FILE), result);
            readVariables(layout.scripts().getOrDefault(build, ""), result);
        }
        return result;
    }

    public static Map<Path, Module> modules(BuildDescriptors descriptors) {
        Map<Path, Module> modules = new LinkedHashMap<>();
        GradleLayout layout = new GradleLayout(descriptors.directory(), descriptors.gradle());
        for (Map.Entry<Path, String> script : layout.scripts().entrySet()) {
            Path module = script.getKey();
            List<GradleScript.Statement> raw = layout.declarations(module);
            List<GradleScript.Statement> declarations = new GradleConfigurations(raw).normalize(raw);
            String text = declarations(declarations, false);
            Path build = layout.root(module);
            Map<String, String> variables = variables(layout, module);
            Map<String, Coordinate> catalog = new HashMap<>();
            readCatalog(build.resolve(CATALOG), catalog);
            readCatalog(module.resolve(CATALOG), catalog);
            List<ProjectEdge> projects = new ArrayList<>();
            Scripts scripts = separateTests(text);
            Declared declared = dependencies(layout, module, scripts.production(), variables, catalog, projects, false);
            List<Coordinate> platforms = new ArrayList<>(declared.platforms());
            JmixBom.version(script.getValue(), false)
                    .or(() -> JmixBom.version(layout.parentScript(module), true))
                    .filter(version -> !version.isEmpty())
                    .map(version -> new Coordinate("io.jmix.bom", "jmix-bom", substitute(version, variables)))
                    .ifPresent(platforms::add);
            Locks locks = lockedVersions(module);
            Path fixtures = module.resolve("src/testFixtures");
            String fixtureText = declarations(declarations, true);
            boolean fixtureModule = !declarations(raw, true).isBlank()
                    || Files.isDirectory(fixtures) && (text.contains("java-test-fixtures") || !fixtureText.isBlank());
            if (fixtureModule) {
                List<ProjectEdge> parents = new ArrayList<>();
                parents.add(new ProjectEdge(module, ""));
                Declared fixture = dependencies(layout, module, fixtureText, variables, catalog, parents, false);
                modules.put(fixtures, new Module(fixture, new Declared(List.of(), List.of()), parents,
                        new Locks(locks.fixtureCompile(), Map.of(), Map.of()),
                        GradlePlatforms.read(layout, module, variables, GradlePlatforms.Scope.FIXTURES),
                        new GradlePlatforms()));
            }
            Declared tests = new Declared(List.of(), List.of());
            if (Files.isDirectory(module.resolve("src/test"))) {
                tests = dependencies(layout, module, scripts.tests(), variables, catalog, projects, true);
                if (fixtureModule) {
                    projects.add(new ProjectEdge(fixtures, "test"));
                }
            }
            Declared main = new Declared(declared.dependencies(), platforms, declared.exported());
            modules.put(module, new Module(main, tests, projects, locks,
                    GradlePlatforms.read(layout, module, variables, GradlePlatforms.Scope.MAIN),
                    GradlePlatforms.read(layout, module, variables, GradlePlatforms.Scope.TEST)));
        }
        return modules;
    }

    public static String declarations(List<GradleScript.Statement> statements, boolean fixtures) {
        StringBuilder text = new StringBuilder();
        for (GradleScript.Statement item : statements) {
            if (item.constraint()) {
                continue;
            }
            Matcher fixture = FIXTURE_CONFIGURATION.matcher(item.text());
            if (fixture.find()) {
                if (fixtures) {
                    String scope = fixture.group(1);
                    text.append(Character.toLowerCase(scope.charAt(0))).append(scope.substring(1))
                            .append(item.text().substring(fixture.end())).append('\n');
                }
            } else if (!fixtures) {
                text.append(item.text()).append('\n');
            }
        }
        return text.toString();
    }

    public static Declared dependencies(GradleLayout layout, Path module, String text, Map<String, String> variables,
                                        Map<String, Coordinate> catalog, List<ProjectEdge> projects, boolean test) {
        Matcher dependency = PROJECT.matcher(text);
        while (dependency.find()) {
            Path target = dependency.group(3) == null ? layout.accessor(module, dependency.group(4))
                    : layout.project(module, dependency.group(3));
            if (target != null) {
                if (dependency.group(2) != null) {
                    target = target.resolve("src/testFixtures");
                }
                projects.add(new ProjectEdge(target, scope(test, EXPORTED.contains(dependency.group(1)))));
            }
        }
        Declared declared = readDeclarations(text, variables, catalog);
        List<Coordinate> external = new ArrayList<>();
        for (Coordinate library : declared.dependencies()) {
            Path target = library.classifier().isEmpty() && library.extension().isEmpty()
                    ? layout.included(module, library) : null;
            if (target == null) {
                external.add(library);
            } else {
                projects.add(new ProjectEdge(target, scope(test, declared.exported().contains(library))));
            }
        }
        return new Declared(external, declared.platforms(), declared.exported());
    }

    public static String scope(boolean test, boolean exported) {
        if (test) {
            return "test";
        }
        return exported ? "" : "implementation";
    }

    // Убираем из основного скрипта всю тестовую зависимость, включая platform(...) на следующей строке.
    private static Scripts separateTests(String text) {
        if (!text.contains("test")) {
            return new Scripts(text, "");
        }
        StringBuilder production = new StringBuilder();
        StringBuilder tests = new StringBuilder();
        Iterator<String> lines = text.lines().iterator();
        boolean argument = false;
        boolean option = false;
        while (lines.hasNext()) {
            String line = lines.next().stripTrailing();
            if (line.isEmpty()) {
                continue;
            }
            Matcher test = TEST_CONFIGURATION.matcher(line);
            if (test.find()) {
                tests.append("implementation").append(line, test.end(), line.length());
            } else if (argument || option && MAP_FIELD.matcher(line).find()) {
                // classifier или ext могут быть на следующей строке той же тестовой зависимости.
                tests.append(line);
            } else {
                if (!line.stripLeading().startsWith("test")) {
                    production.append(line).append('\n');
                }
                argument = false;
                option = false;
                continue;
            }
            tests.append('\n');
            argument = line.endsWith("(");
            option = line.endsWith(",");
        }
        return new Scripts(production.toString(), tests.toString());
    }

    public static void readVariables(String text, Map<String, String> variables) {
        for (GradleScript.Statement statement : GradleScript.read(text.lines()::iterator)) {
            statement.readVariable(variables);
        }
    }

    public static Locks lockedVersions(Path directory) {
        Map<String, String> compile = new HashMap<>();
        Map<String, String> testCompile = new HashMap<>();
        Map<String, String> fixtureCompile = new HashMap<>();
        readText(directory.resolve("gradle.lockfile")).ifPresent(text -> text.lines().forEach(line -> {
            String[] entry = line.strip().split("=", 2);
            if (entry.length != 2 || entry[0].startsWith("#")) {
                return;
            }
            String[] parts = entry[0].split(":");
            if (parts.length != 3 || parts[2].isBlank()) {
                return;
            }
            String module = parts[0] + ":" + parts[1];
            for (String configuration : entry[1].split(",")) {
                switch (configuration.strip()) {
                    case "compileClasspath" -> compile.put(module, parts[2]);
                    case "testCompileClasspath" -> testCompile.put(module, parts[2]);
                    case "testFixturesCompileClasspath" -> fixtureCompile.put(module, parts[2]);
                }
            }
        }));
        return new Locks(Map.copyOf(compile), Map.copyOf(testCompile), Map.copyOf(fixtureCompile));
    }

    public static Declared read(String text, Map<String, String> variables, Map<String, Coordinate> catalog) {
        return readDeclarations(separateTests(GradleScript.declarations(text)).production(), variables, catalog);
    }

    private static Declared readDeclarations(String text, Map<String, String> variables, Map<String, Coordinate> catalog) {
        List<Coordinate> dependencies = new ArrayList<>();
        List<Coordinate> platforms = new ArrayList<>();
        Set<Coordinate> exported = new HashSet<>();
        text.lines().filter(line -> CLASSPATH.matcher(line).find())
                .map(line -> GradleLibrary.parse(line, variables))
                .flatMap(Optional::stream)
                .filter(library -> !library.platform())
                .forEach(library -> {
                    Coordinate coordinate = coordinate(library);
                    dependencies.add(coordinate);
                    if (EXPORTED.contains(library.scope())) {
                        exported.add(coordinate);
                    }
                });
        Matcher alias = CATALOG_NOTATION.matcher(text);
        while (alias.find()) {
            Coordinate coordinate = catalog.get(normalize(alias.group(1)));
            if (coordinate != null) {
                dependencies.add(coordinate);
                Matcher config = CLASSPATH.matcher(alias.group().stripLeading());
                if (config.find() && EXPORTED.contains(config.group())) {
                    exported.add(coordinate);
                }
                if (alias.group().contains("platform(") || alias.group().contains("enforcedPlatform(")) {
                    platforms.add(coordinate);
                }
            }
        }
        collect(PLATFORM.matcher(text), variables, platforms);
        Matcher boot = SPRING_BOOT_PLUGIN.matcher(text);
        while (boot.find()) {
            platforms.add(new Coordinate(SPRING_BOOT_GROUP, SPRING_BOOT_BOM, substitute(boot.group(1), variables)));
        }
        if (!platforms.isEmpty() && !dependencies.isEmpty()) {
            Set<Coordinate> excluded = platforms.size() == 1 ? Set.of(platforms.getFirst()) : new HashSet<>(platforms);
            dependencies.removeAll(excluded);
        }
        return new Declared(dependencies, platforms, Set.copyOf(exported));
    }

    private static Coordinate coordinate(GradleLibrary library) {
        return new Coordinate(library.group(), library.artifact(), library.version(), library.classifier(),
                library.extension());
    }

    private static Optional<Coordinate> notation(String value) {
        return GradleLibrary.notation("", false, value).map(GradleBuildFiles::coordinate);
    }

    private static void collect(Matcher matcher, Map<String, String> variables, List<Coordinate> into) {
        while (matcher.find()) {
            String version = matcher.group(3) == null ? "" : substitute(matcher.group(3), variables);
            into.add(new Coordinate(matcher.group(1), matcher.group(2), version));
        }
    }

    private static void readProperties(Path file, Map<String, String> variables) {
        readText(file).ifPresent(text -> text.lines()
                .map(String::trim)
                .filter(line -> !line.startsWith("#") && line.contains("="))
                .forEach(line -> variables.putIfAbsent(
                        line.substring(0, line.indexOf('=')).trim(), line.substring(line.indexOf('=') + 1).trim())));
    }

    /**
     * [versions] spring = "6.1.0"; [libraries] spring-core = { module = "org.springframework:spring-core",
     * version.ref = "spring" }, а также "g:n:v" и { group = "g", name = "n", version = "v" }
     */
    private static void readCatalog(Path file, Map<String, Coordinate> catalog) {
        Optional<String> text = readText(file);
        if (text.isEmpty()) {
            return;
        }
        Map<String, String> versions = new HashMap<>();
        String section = "";
        List<String[]> libraries = new ArrayList<>();
        for (String raw : text.get().lines().toList()) {
            String line = LINE_COMMENT.matcher(raw).replaceAll("").trim();
            if (line.startsWith("[")) {
                section = line;
                continue;
            }
            int equals = line.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String key = line.substring(0, equals).trim();
            String value = line.substring(equals + 1).trim();
            if ("[versions]".equals(section)) {
                versions.put(key, unquote(value));
            } else if ("[libraries]".equals(section)) {
                libraries.add(new String[] {key, value});
            }
        }
        for (String[] library : libraries) {
            parseLibrary(library[1], versions).ifPresent(found -> catalog.put(normalize(library[0]), found));
        }
    }

    private static Optional<Coordinate> parseLibrary(String value, Map<String, String> versions) {
        if (value.startsWith("\"")) {
            return notation(unquote(value));
        }
        String module = field(value, "module");
        String group = module.contains(":") ? module.substring(0, module.indexOf(':')) : field(value, "group");
        String name = module.contains(":") ? module.substring(module.indexOf(':') + 1) : field(value, "name");
        String version = field(value, "version");
        String reference = field(value, "version.ref");
        if (!reference.isEmpty()) {
            version = versions.getOrDefault(reference, "");
        }
        return group.isEmpty() || name.isEmpty() ? Optional.empty() : Optional.of(new Coordinate(group, name, version));
    }

    // module = "g:n" внутри { ... }
    private static String field(String value, String name) {
        Matcher matcher = Pattern.compile("(?:^|[{,\\s])" + Pattern.quote(name) + "\\s*=\\s*\"([^\"]*)\"").matcher(value);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String unquote(String value) {
        return OUTER_QUOTES.matcher(value).replaceAll("");
    }

    // spring-boot-starter и spring_boot_starter в каталоге - это libs.spring.boot.starter в build.gradle
    private static String normalize(String alias) {
        return ALIAS_SEPARATOR.matcher(alias).replaceAll(".").toLowerCase();
    }

    public static Optional<String> readText(Path file) {
        try {
            return Files.isRegularFile(file) ? Optional.of(Files.readString(file, StandardCharsets.UTF_8)) : Optional.empty();
        } catch (IOException | RuntimeException exception) {
            return Optional.empty();
        }
    }
}
