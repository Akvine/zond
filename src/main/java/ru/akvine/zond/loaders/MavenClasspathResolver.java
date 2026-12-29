package ru.akvine.zond.loaders;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import ru.akvine.zond.config.ZondSettings;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Находит библиотеки проверяемого проекта без запуска Maven и Gradle: читает его pom.xml и build.gradle, а jar-файлы
 * и описания зависимостей берет из локального репозитория (~/.m2/repository) и кэша Gradle
 * (~/.gradle/caches/modules-2/files-2.1).
 * <p>
 * Версия зависимости берется оттуда же, откуда ее взял бы Maven: из самой зависимости, из
 * dependencyManagement проекта, его родительских pom.xml и подключенных BOM (так задает версии Spring Boot).
 * Порядок объявления, версии, исключения и локальные проекты учитываются отдельно для каждого потребителя.
 * Настраиваемые скрипты сборки и произвольная активация профилей остаются за пределами статической модели.
 */
@Component
public class MavenClasspathResolver {
    private static final String POM_FILE = "pom.xml";
    private static final String DEFAULT_PARENT_PATH = "../pom.xml";
    private static final String SETTINGS_FILE = "settings.xml";
    private static final String LOCAL_REPOSITORY = "localRepository";
    private static final String GRADLE_USER_HOME = "GRADLE_USER_HOME";
    private static final Path GRADLE_FILES = Path.of("caches", "modules-2", "files-2.1");
    private static final Pattern COORDINATE = Pattern.compile("[\\w.+-]+");

    // Каталоги сборки и служебные: там лежат копии pom.xml либо чужие проекты
    private static final Set<String> SKIPPED_DIRECTORIES =
            Set.of("build", "target", "out", "node_modules", ".git", ".gradle", ".idea");

    private static final String POM_TYPE = "pom";
    private static final String JAR_TYPE = "jar";

    // Защита от pom-файлов, ссылающихся друг на друга, и от слишком длинных цепочек
    private static final int MAX_PARENTS = 20;

    /**
     * @param jars       найденные jar-файлы
     * @param missing    зависимости, которых в локальном репозитории нет: проект еще не собирали либо
     *                   библиотека лежит в недоступном репозитории
     * @param repository где искали
     * @param gradleCache кэш Gradle, если в нем что-то нашлось; иначе пусто
     */
    public record Resolved(List<Path> jars, List<String> missing, Path repository, Optional<Path> gradleCache,
                           ModuleClasspath modules) {
    }

    public record Dependency(String group, String artifact, String version, String scope, String type, boolean optional,
                             Set<String> exclusions, String classifier, boolean artifactOnly) {

        public Dependency(String group, String artifact, String version, String scope, String type, boolean optional,
                          Set<String> exclusions) {
            this(group, artifact, version, scope, type, optional, exclusions, "", false);
        }

        public String moduleKey() {
            return group + ":" + artifact;
        }

        /** Maven разрешает конфликты версий отдельно для типа и классификатора артефакта. */
        public String key() {
            if (JAR_TYPE.equals(type) && classifier.isEmpty()) {
                return moduleKey();
            }
            return moduleKey() + ":" + type + ":" + classifier;
        }

        public String display(String resolvedVersion) {
            String suffix = classifier.isEmpty() ? "" : ":" + classifier;
            if (!JAR_TYPE.equals(type) && !POM_TYPE.equals(type)) {
                suffix += "@" + type;
            }
            return moduleKey() + (resolvedVersion.isEmpty() ? "" : ":" + resolvedVersion) + suffix;
        }
    }

    /**
     * pom.xml после наследования: со свойствами и версиями от родителей и подключенных BOM
     *
     * @param management версии, области видимости и исключения из dependencyManagement
     */
    public record Model(
            String group, String artifact, String version, String packaging, Map<String, String> properties,
            MavenManagement management, List<Dependency> dependencies, Map<String, String> testManaged,
            MavenDeclarations declarations) {
        public Model(String group, String artifact, String version, String packaging, Map<String, String> properties,
                     Map<String, String> managed, List<Dependency> dependencies, Map<String, String> testManaged) {
            this(group, artifact, version, packaging, properties, new MavenManagement(managed, Map.of()),
                    dependencies, testManaged, MavenDeclarations.EMPTY);
        }

        public Map<String, String> managed() {
            return management.versions();
        }

        public Model(String group, String artifact, String version, String packaging, Map<String, String> properties,
                     Map<String, String> managed, List<Dependency> dependencies) {
            this(group, artifact, version, packaging, properties, managed, dependencies, Map.of());
        }
    }

    private final Path repository;
    // Кэш Gradle: <группа>/<артефакт>/<версия>/<хеш>/<артефакт>-<версия>.jar
    private final Path gradleCache;
    public record Artifact(String group, String name, String version, String extension, String classifier) {
        public Artifact(String group, String name, String version, String extension) {
            this(group, name, version, extension, "");
        }

        public String fileName() {
            String suffix = classifier.isEmpty() ? "" : "-" + classifier;
            return name + "-" + version + suffix + "." + extension;
        }
    }

    private final Map<Path, Optional<Model>> models = new HashMap<>();
    private final Map<Artifact, Optional<Path>> files = new HashMap<>();
    private BootArtifacts packaged;
    private MavenReactor reactor = new MavenReactor(Set.of(), Map.of());
    private final Set<Path> projectPoms = new LinkedHashSet<>();
    private final Set<String> missingModels = new LinkedHashSet<>();

    @Autowired
    public MavenClasspathResolver(ZondSettings settings) {
        this(settings.mavenRepository().orElseGet(MavenClasspathResolver::defaultRepository), defaultGradleCache());
    }

    public MavenClasspathResolver(Path repository) {
        this(repository, defaultGradleCache());
    }

    public MavenClasspathResolver(Path repository, Path gradleCache) {
        this.repository = repository;
        this.gradleCache = gradleCache;
    }

    /** Каждому файлу соответствует ближайший родительский модуль. */
    public Resolved resolve(Path root) {
        return resolve(root, null);
    }

    /** Распакованные библиотеки действуют только пока вызывающий код держит открытым packaged. */
    public synchronized Resolved resolve(Path root, BootArtifacts packaged) {
        clearResolution();
        try {
            Map<Path, Model> projects = new LinkedHashMap<>();
            Map<Path, GradleBuildFiles.Locks> locks = new HashMap<>();
            for (Path file : findPoms(root)) {
                projectPoms.add(file.toAbsolutePath().normalize());
            }
            if (!projectPoms.isEmpty()) {
                reactor = new MavenReactor(projectPoms, MavenCiVersions.read(root));
            }
            for (Path pom : projectPoms) {
                model(pom, 0).ifPresent(value -> projects.put(pom.toAbsolutePath().normalize().getParent(), value));
            }
            GradleBuildFiles.modules(root).forEach((module, gradle) -> {
                if (!projects.containsKey(module)) {
                    projects.put(module, gradleModel(module, gradle));
                    locks.put(module, gradle.locks());
                }
            });
            if (packaged != null) {
                packaged.index(projects.keySet());
                this.packaged = packaged;
            }
            Map<String, Path> local = new HashMap<>();
            projects.forEach((module, model) -> {
                local.putIfAbsent(model.group() + ":" + model.artifact() + ":" + model.version(), module);
                local.put(gradleKey(module) + ":local", module);
            });
            Set<Path> jars = new LinkedHashSet<>();
            Set<String> missing = new LinkedHashSet<>();
            Map<Path, ModuleClasspath.Scope> scopes = new LinkedHashMap<>();
            for (Path module : projects.keySet()) {
                GradleBuildFiles.Locks locked = locks.getOrDefault(module, GradleBuildFiles.Locks.EMPTY);
                ModuleDependencies graph = new ModuleDependencies(
                        this, local, projects, module, locked.compile(), missing, false);
                ModuleClasspath.Scope scope = graph.resolve();
                scopes.put(module, scope);
                jars.addAll(scope.jars());
                Path tests = module.resolve("src/test");
                if (Files.isDirectory(tests) && !projects.containsKey(tests)) {
                    ModuleDependencies testGraph = new ModuleDependencies(
                            this, local, projects, module, locked.testCompile(), missing, true);
                    ModuleClasspath.Scope testScope = testGraph.resolve();
                    scopes.put(tests, testScope);
                    jars.addAll(testScope.jars());
                }
            }
            boolean fromGradle = jars.stream().anyMatch(jar -> jar.startsWith(gradleCache));
            return new Resolved(List.copyOf(jars), List.copyOf(missing), repository,
                    fromGradle ? Optional.of(gradleCache) : Optional.empty(),
                    new ModuleClasspath(scopes, missingModels.stream().sorted().toList()));
        } finally {
            clearResolution();
        }
    }

    private void clearResolution() {
        packaged = null;
        reactor = new MavenReactor(Set.of(), Map.of());
        projectPoms.clear();
        missingModels.clear();
        models.clear();
        files.clear();
    }

    public String gradleKey(Path path) {
        return "gradle-project:" + path.toUri().toASCIIString();
    }

    private Map<String, String> platformVersions(List<GradleBuildFiles.Coordinate> platforms) {
        if (platforms.isEmpty()) {
            return Map.of();
        }
        Map<String, String> managed = new LinkedHashMap<>();
        for (GradleBuildFiles.Coordinate platform : platforms) {
            if (isResolved(platform.version())) {
                artifactFile(platform.group(), platform.artifact(), platform.version(), POM_TYPE)
                        .flatMap(bom -> model(bom, 1))
                        .ifPresentOrElse(bom -> bom.managed().forEach(managed::putIfAbsent),
                                () -> missingModels.add("BOM " + platform.group() + ":" + platform.artifact()
                                        + ":" + platform.version()));
            }
        }
        return managed;
    }

    public Model gradleModel(Path module, GradleBuildFiles.Module gradle) {
        List<Dependency> dependencies = new ArrayList<>();
        for (GradleBuildFiles.Coordinate coordinate : gradle.libraries().dependencies()) {
            dependencies.add(gradleDependency(coordinate, ""));
        }
        for (GradleBuildFiles.Coordinate coordinate : gradle.tests().dependencies()) {
            dependencies.add(gradleDependency(coordinate, "test"));
        }
        for (Path target : gradle.projects()) {
            dependencies.add(new Dependency("gradle-project", target.toUri().toASCIIString(), "local",
                    "", JAR_TYPE, false, Set.of()));
        }
        return new Model("gradle-project", module.toUri().toASCIIString(), "local", JAR_TYPE,
                Map.of(), platformVersions(gradle.libraries().platforms()), dependencies,
                platformVersions(gradle.tests().platforms()));
    }

    private Dependency gradleDependency(GradleBuildFiles.Coordinate coordinate, String scope) {
        // Запись g:a:v@jar запрашивает только артефакт, без транзитивных зависимостей.
        boolean artifactOnly = !coordinate.extension().isEmpty();
        return new Dependency(coordinate.group(), coordinate.artifact(), coordinate.version(), scope,
                artifactOnly ? coordinate.extension() : JAR_TYPE, false, artifactOnly ? Set.of("*:*") : Set.of(),
                coordinate.classifier(), artifactOnly);
    }

    // Версия задана и это не диапазон [1.0,2.0) и не неподставленное свойство
    public boolean isResolved(String version) {
        return !version.isEmpty() && !version.contains("$") && !version.contains("[") && !version.contains("(")
                && !version.contains(",") && !version.endsWith("+");
    }

    public Optional<String> latestInstalled(Dependency dependency, String requested) {
        if (!valid(dependency.group()) || !valid(dependency.artifact())) {
            return Optional.empty();
        }
        Set<String> installed = new LinkedHashSet<>();
        for (Path directory : List.of(artifactDirectory(dependency.group(), dependency.artifact()),
                gradleDirectory(dependency.group(), dependency.artifact()))) {
            if (!Files.isDirectory(directory)) {
                continue;
            }
            try (Stream<Path> versions = Files.list(directory)) {
                versions.filter(Files::isDirectory).map(version -> version.getFileName().toString()).forEach(installed::add);
            } catch (IOException exception) {
                // Каталог не прочитался - судим по другому
            }
        }
        // Maven оставляет каталоги и после неудачной загрузки (.lastUpdated), и после чтения одного POM.
        // Они не должны вытеснять доступный JAR. Для указанной явно версии этот подбор не применяется.
        // Содержимое собранных приложений не подтверждает доступность версии в репозитории.
        return InstalledVersions.latest(requested, installed, found ->
                cachedFile(new Artifact(dependency.group(), dependency.artifact(), found,
                        dependency.type(), dependency.classifier())).isPresent());
    }

    /** Для неопределённой версии не используем библиотеку, заведомо нарушающую границы диапазона. */
    public boolean accepts(String requested, String candidate) {
        return InstalledVersions.selection(requested).flatMap(selection -> selection.match(candidate)).isPresent();
    }

    public int compareNumbers(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            BigInteger x = i < a.length ? new BigInteger(a[i]) : BigInteger.ZERO;
            BigInteger y = i < b.length ? new BigInteger(b[i]) : BigInteger.ZERO;
            int result = x.compareTo(y);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    /**
     * @return файл артефакта в репозитории Maven (группа/артефакт/версия/артефакт-версия.jar) либо в кэше Gradle,
     * где jar и pom лежат в разных подкаталогах по хешу
     */
    public Optional<Path> artifactFile(String group, String artifact, String version, String extension) {
        return artifactFile(group, artifact, version, extension, "");
    }

    public Optional<Path> artifactFile(String group, String artifact, String version, String extension, String classifier) {
        Optional<Path> cached = cachedFile(new Artifact(group, artifact, version, extension, classifier));
        if (cached.isPresent() || packaged == null || !JAR_TYPE.equals(extension) || !classifier.isEmpty()) {
            return cached;
        }
        return packaged.find(group, artifact, version);
    }

    private Optional<Path> cachedFile(Artifact key) {
        if (!valid(key.group()) || !valid(key.name()) || !valid(key.version()) || !valid(key.extension())
                || !key.classifier().isEmpty() && !valid(key.classifier())) {
            return Optional.empty();
        }
        return files.computeIfAbsent(key, this::locateCached);
    }

    public boolean valid(String part) {
        return !part.equals(".") && !part.equals("..") && COORDINATE.matcher(part).matches();
    }

    public Optional<Path> locate(String group, String artifact, String version, String extension) {
        return artifactFile(group, artifact, version, extension);
    }

    private Optional<Path> locateCached(Artifact artifact) {
        String fileName = artifact.fileName();
        Path maven = artifactDirectory(artifact.group(), artifact.name()).resolve(artifact.version()).resolve(fileName);
        if (Files.isRegularFile(maven)) {
            return Optional.of(maven);
        }
        return gradleFile(gradleDirectory(artifact.group(), artifact.name()).resolve(artifact.version()), fileName);
    }

    private Optional<Path> gradleFile(Path versionDirectory, String fileName) {
        if (!Files.isDirectory(versionDirectory)) {
            return Optional.empty();
        }
        try (Stream<Path> hashes = Files.list(versionDirectory)) {
            return hashes.map(hash -> hash.resolve(fileName)).filter(Files::isRegularFile).sorted().findFirst();
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    private Path gradleDirectory(String group, String artifact) {
        return gradleCache.resolve(group).resolve(artifact);
    }

    private Path artifactDirectory(String group, String artifact) {
        Path directory = repository;
        for (String part : group.split("\\.")) {
            directory = directory.resolve(part);
        }
        return directory.resolve(artifact);
    }

    // ------------------------------------------------------------------------------------------ pom.xml

    public Optional<Model> model(Path pom, int level) {
        Path file = pom.toAbsolutePath().normalize();
        Optional<Model> known = models.get(file);
        if (known != null) {
            return known;
        }
        // Пока pom разбирается, для ссылающихся на него он пуст: иначе два pom, указывающих друг на друга,
        // разбирались бы бесконечно
        models.put(file, Optional.empty());
        Optional<Model> model = level > MAX_PARENTS ? Optional.empty() : read(file, level);
        models.put(file, model);
        return model;
    }

    private Optional<Model> read(Path file, int level) {
        Optional<XmlElement> root = reactor.take(file);
        if (root.isEmpty()) {
            return Optional.empty();
        }
        XmlElement project = root.get();

        Optional<XmlElement> parentElement = project.child("parent");
        Optional<Model> parent = parentElement.flatMap(element -> parentPom(file, element, level))
                .flatMap(parentFile -> model(parentFile, level + 1));

        if (parentElement.isPresent() && parent.isEmpty() && projectPoms.contains(file)) {
            XmlElement requested = parentElement.get();
            missingModels.add("parent " + requested.childText("groupId") + ":" + requested.childText("artifactId")
                    + ":" + requested.childText("version"));
        }
        String parentGroup = parentElement.map(element -> element.childText("groupId")).orElse("");
        String parentVersion = parentElement.map(element -> element.childText("version")).orElse("");
        String group = project.childText("groupId").isEmpty() ? parentGroup : project.childText("groupId");
        String version = project.childText("version").isEmpty() ? parentVersion : project.childText("version");
        String artifact = project.childText("artifactId");

        Map<String, String> properties = new HashMap<>(parent.map(Model::properties).orElse(Map.of()));
        MavenExpressions.addProperties(project, properties);
        List<XmlElement> profiles = MavenExpressions.activeDefaults(project);
        profiles.forEach(profile -> MavenExpressions.addProperties(profile, properties));
        if (projectPoms.contains(file)) {
            properties.putAll(reactor.overrides());
        }
        for (String prefix : List.of("project.", "pom.", "")) {
            properties.put(prefix + "version", version);
            properties.put(prefix + "groupId", group);
            properties.put(prefix + "artifactId", artifact);
        }
        String parentArtifact = parentElement.map(element -> element.childText("artifactId")).orElse("");
        for (String prefix : List.of("project.parent.", "pom.parent.", "parent.")) {
            properties.put(prefix + "version", parentVersion);
            properties.put(prefix + "groupId", parentGroup);
            properties.put(prefix + "artifactId", parentArtifact);
        }
        MavenDeclarations templates = MavenDeclarations.read(project, profiles,
                parent.map(Model::declarations).orElse(MavenDeclarations.EMPTY));
        MavenManagement management = MavenManagement.build(templates.evaluate(properties, true),
                bom -> importedModel(file, bom, level));
        List<Dependency> dependencies = templates.evaluate(properties, false).stream().map(management::apply).toList();
        return Optional.of(new Model(MavenExpressions.resolve(group, properties),
                MavenExpressions.resolve(artifact, properties), MavenExpressions.resolve(version, properties),
                project.childText("packaging"), Map.copyOf(properties), management, dependencies, Map.of(), templates));
    }

    public Optional<Model> importedModel(Path file, Dependency bom, int level) {
        Optional<Model> imported = isResolved(bom.version())
                ? reactor.find(file, bom).or(() -> artifactFile(
                        bom.group(), bom.artifact(), bom.version(), POM_TYPE, bom.classifier()))
                        .flatMap(bomFile -> model(bomFile, level + 1))
                : Optional.empty();
        if (imported.isEmpty() && projectPoms.contains(file)) {
            missingModels.add("BOM " + bom.display(bom.version()));
        }
        return imported;
    }

    // Родитель лежит рядом (многомодульный проект) либо в репозитории
    public Optional<Path> parentPom(Path file, XmlElement parent, int level) {
        String relativePath = parent.child("relativePath").map(XmlElement::text).orElse(DEFAULT_PARENT_PATH);
        Path directory = file.getParent();
        if (!relativePath.isBlank() && directory != null) {
            try {
                Path local = directory.resolve(relativePath).normalize();
                Path localPom = Files.isDirectory(local) ? local.resolve(POM_FILE) : local;
                if (Files.isRegularFile(localPom) && model(localPom, level + 1)
                        .filter(candidate -> candidate.group().equals(parent.childText("groupId"))
                                && candidate.artifact().equals(parent.childText("artifactId"))
                                && (candidate.version().equals(parent.childText("version"))
                                || !isResolved(parent.childText("version")))).isPresent()) {
                    return Optional.of(localPom);
                }
            } catch (InvalidPathException exception) {
                // В relativePath бывает записано не то, что путь: <relativePath>org.apache:apache</relativePath>
            }
        }
        Dependency coordinates = new Dependency(
                parent.childText("groupId"), parent.childText("artifactId"), parent.childText("version"), "", POM_TYPE, false, Set.of());
        if (!isResolved(coordinates.version())) {
            return Optional.empty();
        }
        return reactor.find(file, coordinates).or(() ->
                artifactFile(coordinates.group(), coordinates.artifact(), coordinates.version(), POM_TYPE));
    }

    private List<Path> findPoms(Path root) {
        Path directory = Files.isDirectory(root) ? root : root.toAbsolutePath().getParent();
        if (directory == null || !Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.filter(path -> path.getFileName() != null && POM_FILE.equals(path.getFileName().toString()))
                    .filter(path -> {
                        for (Path part : directory.relativize(path)) {
                            if (SKIPPED_DIRECTORIES.contains(part.toString())) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .sorted()
                    .toList();
        } catch (IOException | RuntimeException exception) {
            return List.of();
        }
    }

    // ~/.gradle/caches/modules-2/files-2.1 либо тот же каталог внутри GRADLE_USER_HOME
    private static Path defaultGradleCache() {
        String userHome = System.getenv(GRADLE_USER_HOME);
        Path home = userHome == null || userHome.isBlank()
                ? Path.of(System.getProperty("user.home", "."), ".gradle")
                : Path.of(userHome);
        return home.resolve(GRADLE_FILES);
    }

    // ~/.m2/repository, если в ~/.m2/settings.xml не указан другой каталог
    private static Path defaultRepository() {
        Path home = Path.of(System.getProperty("user.home", "."), ".m2");
        Path settings = home.resolve(SETTINGS_FILE);
        try {
            if (Files.isRegularFile(settings)) {
                Optional<String> configured = XmlParser.parse(Files.readAllLines(settings, StandardCharsets.UTF_8))
                        .map(root -> root.childText(LOCAL_REPOSITORY))
                        .filter(path -> !path.isBlank() && !path.contains("$"));
                if (configured.isPresent()) {
                    return Path.of(configured.get());
                }
            }
        } catch (IOException | RuntimeException exception) {
            // Нечитаемые настройки Maven - не повод отказываться от каталога по умолчанию
        }
        return home.resolve("repository");
    }
}
