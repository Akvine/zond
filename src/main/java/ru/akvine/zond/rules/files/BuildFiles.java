package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.GradleLibrary;
import ru.akvine.zond.parsers.GradleScript;
import ru.akvine.zond.parsers.MavenExpressions;
import ru.akvine.zond.parsers.XmlElement;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Зависимости из pom.xml и build.gradle. pom.xml разбирается как XML, версии вида ${...} подставляются
 * из properties самого файла и родительских pom.xml. build.gradle - программа на Groovy или Kotlin,
 * поэтому учитываются только статические координаты и локальные значения переменных.
 */
public final class BuildFiles {
    private BuildFiles() {
    }

    private static final String TEST_SCOPE = "test";
    private static final String DEFAULT_SCOPE = "compile";

    private static final String DEPENDENCY = "dependency";
    private static final String DEPENDENCIES = "dependencies";
    private static final String MANAGEMENT = "dependencyManagement";
    private static final String GROUP_ID = "groupId";
    private static final String ARTIFACT_ID = "artifactId";
    private static final String VERSION = "version";
    private static final String SCOPE = "scope";

    private static final Set<String> GRADLE_CONFIGURATIONS = Set.of(
            "implementation", "api", "compileOnly", "compileOnlyApi", "runtimeOnly", "annotationProcessor",
            "developmentOnly", "compile", "runtime", "kapt", "testImplementation", "testCompileOnly",
            "testRuntimeOnly", "testAnnotationProcessor", "testCompile", "testRuntime", "testFixturesImplementation",
            "testFixturesApi", "integrationTestImplementation");

    /** Профиль Maven меняет контекст объявления. Тип и classifier различают варианты артефакта. */
    public record Variant(String type, String classifier, String profile) {
        public static final Variant DEFAULT = new Variant("jar", "", "");

        public Variant {
            if (type.isBlank()) {
                type = "jar";
            }
        }
    }

    /**
     * @param scope   область в Maven (compile, test, provided) либо конфигурация в Gradle (implementation)
     * @param version версия либо пустая строка, если она задается не здесь; ${...} уже заменено значением,
     *                если его удалось найти
     * @param managed объявлена в dependencyManagement либо как platform(...) в Gradle: это не сама зависимость,
     *                а только ее версия
     */
    public record Dependency(String group, String artifact, String version, String scope, int line, boolean managed,
                             Variant variant) {

        public Dependency(String group, String artifact, String version, String scope, int line, boolean managed) {
            this(group, artifact, version, scope, line, managed, Variant.DEFAULT);
        }

        public String coordinates() {
            return group + ":" + artifact;
        }

        public boolean isTestOnly() {
            return TEST_SCOPE.equals(scope) || scope.startsWith(TEST_SCOPE) || scope.startsWith("integrationTest");
        }
    }

    /** Индекс хранит только результат разбора файлов сборки и живёт до конца текущего сканирования. */
    public static final class Index {
        private final MavenPoms poms;
        private final Map<Path, List<Dependency>> dependencies = new ConcurrentHashMap<>();

        private Index(MavenPoms poms) {
            this.poms = poms;
        }

        public List<Dependency> dependencies(TextFile file) {
            if (!TextFiles.isPom(file) && !TextFiles.isGradle(file)) {
                return List.of();
            }
            return dependencies.computeIfAbsent(file.path(), path -> TextFiles.isGradle(file)
                    ? List.copyOf(gradleDependencies(file))
                    : poms.model(file).map(BuildFiles::dependencies).orElse(List.of()));
        }
    }

    public record Modules(Set<String> names) {
    }

    public static List<Dependency> dependencies(TextFile file, ScanContext context) {
        return context.indexes().project(Index.class, () -> new Index(MavenPoms.of(context))).dependencies(file);
    }

    public static List<Dependency> dependencies(TextFile file, List<TextFile> allFiles) {
        return new Index(new MavenPoms(allFiles)).dependencies(file);
    }

    public static Set<String> ownModules(ScanContext context) {
        return context.indexes().project(Modules.class, () -> new Modules(MavenPoms.of(context).ownModules())).names();
    }

    public static Set<String> ownModules(List<TextFile> allFiles) {
        return new MavenPoms(allFiles).ownModules();
    }

    private static List<Dependency> dependencies(MavenPoms.Model model) {
        List<Dependency> result = new ArrayList<>();
        collect(model.root(), "", model.properties(), result);
        for (XmlElement block : model.root().children("profiles")) {
            for (XmlElement profile : block.children("profile")) {
                String name = profile.child("id").map(XmlElement::text).orElse("default");
                collect(profile, name, model.forProfile(profile), result);
            }
        }
        return List.copyOf(result);
    }

    // Вложенные секции плагинов, отчётов и exclusions не добавляют зависимости в приложение.
    private static void collect(XmlElement owner, String profile, Map<String, String> properties,
                                List<Dependency> found) {
        for (XmlElement child : owner.children()) {
            if (child.name().equals(DEPENDENCIES)) {
                collectDependencies(child, false, profile, properties, found);
            } else if (child.name().equals(MANAGEMENT)) {
                for (XmlElement block : child.children(DEPENDENCIES)) {
                    collectDependencies(block, true, profile, properties, found);
                }
            }
        }
    }

    private static void collectDependencies(XmlElement block, boolean managed, String profile,
                                            Map<String, String> properties, List<Dependency> found) {
        for (XmlElement dependency : block.children(DEPENDENCY)) {
            found.add(dependency(dependency, managed, profile, properties));
        }
    }

    public static Dependency dependency(XmlElement element, boolean managed, String profile,
                                        Map<String, String> properties) {
        String scope = MavenExpressions.resolve(element.childText(SCOPE), properties);
        return new Dependency(
                MavenExpressions.resolve(element.childText(GROUP_ID), properties),
                MavenExpressions.resolve(element.childText(ARTIFACT_ID), properties),
                MavenExpressions.resolve(element.childText(VERSION), properties),
                scope.isEmpty() ? DEFAULT_SCOPE : scope, element.line(), managed,
                new Variant(MavenExpressions.resolve(element.childText("type"), properties),
                        MavenExpressions.resolve(element.childText("classifier"), properties), profile));
    }

    private static List<Dependency> gradleDependencies(TextFile file) {
        List<Dependency> dependencies = new ArrayList<>();
        Map<String, String> variables = new HashMap<>();
        for (GradleScript.Statement statement : GradleScript.read(file.lines())) {
            statement.readVariable(variables);
            GradleLibrary.parse(statement.text(), variables)
                    .filter(library -> GRADLE_CONFIGURATIONS.contains(library.scope()))
                    .ifPresent(library -> dependencies.add(new Dependency(
                            library.group(), library.artifact(), library.version(), library.scope(), statement.line(),
                            statement.constraint() || library.platform(),
                            new Variant(library.extension(), library.classifier(), ""))));
        }
        return dependencies;
    }
}
