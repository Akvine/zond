package ru.akvine.zond.loaders;

import ru.akvine.zond.loaders.GradleBuildFiles.Coordinate;
import ru.akvine.zond.parsers.GradleLibrary;
import ru.akvine.zond.parsers.GradleScript.Statement;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Локальные java-platform, импортированные ими BOM и ограничения версий. Сами ограничения не добавляют JAR. */
public final class GradlePlatforms {
    public enum Scope {
        MAIN("compileClasspath", Set.of("implementation", "api", "compileOnly", "compileOnlyApi", "compile")),
        TEST("testCompileClasspath", Set.of("testImplementation", "testCompileOnly", "testApi", "testCompile")),
        FIXTURES("testFixturesCompileClasspath", Set.of("testFixturesImplementation", "testFixturesApi",
                "testFixturesCompileOnly", "testFixturesCompileOnlyApi"));

        private final String classpath;
        private final Set<String> names;

        private Scope(String classpath, Set<String> names) {
            this.classpath = classpath;
            this.names = names;
        }
    }

    private static final Pattern LOCAL = Pattern.compile(
            "^(\\w+)\\s*\\(?\\s*(platform|enforcedPlatform)\\s*\\(\\s*(?:dependencies\\.)?"
                    + "(?:project\\s*\\(\\s*(?:path\\s*[:=]\\s*)?['\"]:?([\\w.:-]+)['\"]\\s*\\)"
                    + "|projects\\.([\\w.]+))\\s*\\)\\s*\\)?$");
    private static final Set<String> PUBLIC = Set.of("api", "compileOnlyApi");

    public record Request(Path target, boolean enforced) {
    }

    private final Map<String, String> constraints = new LinkedHashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Set<Coordinate> platforms = new LinkedHashSet<>();
    private final Map<String, String> enforced = new LinkedHashMap<>();
    private final Set<Coordinate> enforcedPlatforms = new LinkedHashSet<>();
    private final ArrayDeque<Request> pending = new ArrayDeque<>();
    private final Set<Request> visited = new HashSet<>();

    public GradlePlatforms() {
    }

    public static GradlePlatforms read(GradleLayout layout, Path module, Map<String, String> variables, Scope scope) {
        GradlePlatforms result = new GradlePlatforms();
        List<Statement> own = layout.declarations(module);
        result.collect(layout, module, variables, own, configurations(scope, own), false);
        while (!result.pending.isEmpty()) {
            Request request = result.pending.removeFirst();
            if (!result.visited.add(request)) {
                continue;
            }
            Path target = request.target();
            List<Statement> declarations = layout.declarations(target);
            boolean platform = declarations.stream().map(Statement::text).anyMatch(GradlePlatforms::platformPlugin);
            if (platform) {
                result.collect(layout, target, GradleBuildFiles.variables(layout, target), declarations,
                        PUBLIC, request.enforced());
            }
        }
        return result;
    }

    public static boolean platformPlugin(String declaration) {
        return declaration.equals("javaPlatform") || declaration.equals("`java-platform`")
                || declaration.contains("java-platform") && !declaration.endsWith("apply false")
                && (declaration.startsWith("id(") || declaration.startsWith("id ") || declaration.startsWith("apply "));
    }

    /** Поддерживаем явное наследование конфигурации и matching для всех *Classpath. */
    public static Set<String> configurations(Scope scope, List<Statement> statements) {
        return new GradleConfigurations(statements).compile(scope.classpath, scope.names);
    }

    public void collect(GradleLayout layout, Path module, Map<String, String> variables, List<Statement> declarations,
                        Set<String> scopes, boolean force) {
        for (Statement statement : declarations) {
            String text = statement.text();
            if (!statement.constraint() && !text.contains("platform") && !text.contains("enforcedPlatform")) {
                continue;
            }
            Matcher project = LOCAL.matcher(text);
            if (project.matches() && scopes.contains(project.group(1))) {
                Path target = project.group(3) == null ? layout.accessor(module, project.group(4))
                        : layout.project(module, project.group(3));
                if (target != null && layout.scripts().containsKey(target)) {
                    pending.addLast(new Request(target, force || project.group(2).equals("enforcedPlatform")));
                }
                continue;
            }
            GradleLibrary library = GradleLibrary.parse(text, variables).orElse(null);
            if (library == null || !scopes.contains(library.scope()) || library.version().isEmpty()) {
                continue;
            }
            if (library.platform()) {
                Coordinate bom = new Coordinate(library.group(), library.artifact(), library.version());
                platforms.add(bom);
                if (force || text.contains("enforcedPlatform")) {
                    enforcedPlatforms.add(bom);
                }
            } else if (statement.constraint() && library.classifier().isEmpty() && library.extension().isEmpty()) {
                add(library.group() + ":" + library.artifact(), library.version(), force);
            }
        }
    }

    public void add(String key, String version, boolean force) {
        // При противоречии без однозначного выбора остаётся только ориентировочная версия из кэша.
        if (ambiguous.contains(key)) {
            return;
        }
        String previous = constraints.putIfAbsent(key, version);
        if (previous != null && !previous.equals(version)) {
            constraints.remove(key);
            enforced.remove(key);
            ambiguous.add(key);
        } else if (force) {
            enforced.put(key, version);
        }
    }

    public Map<String, String> managed(MavenClasspathResolver resolver, List<Coordinate> direct) {
        Set<Coordinate> all = new LinkedHashSet<>(direct);
        all.addAll(platforms);
        Map<String, String> selected = new LinkedHashMap<>(resolver.platformVersions(List.copyOf(all)));
        selected.putAll(constraints);
        ambiguous.forEach(selected::remove);
        return Map.copyOf(selected);
    }

    public Map<String, String> forced(MavenClasspathResolver resolver) {
        if (enforcedPlatforms.isEmpty()) {
            return Map.copyOf(enforced);
        }
        Map<String, String> selected = new HashMap<>(resolver.platformVersions(List.copyOf(enforcedPlatforms)));
        selected.putAll(enforced);
        ambiguous.forEach(selected::remove);
        return Map.copyOf(selected);
    }
}
