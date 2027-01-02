package ru.akvine.zond.loaders;

import ru.akvine.zond.loaders.MavenClasspathResolver.Dependency;
import ru.akvine.zond.loaders.MavenClasspathResolver.Model;
import ru.akvine.zond.models.ModuleClasspath;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Разрешение в ширину для одного потребителя. Выбранная версия не зависит от порядка обхода соседних модулей. */
public final class ModuleDependencies {
    private static final Pattern NUMERIC_VERSION = Pattern.compile("[0-9]+(?:\\.[0-9]+)*");
    private static final int MAX_DEPTH = 15;
    private static final Set<String> NOT_TRANSITIVE = Set.of("test", "provided", "system", "implementation");

    public record Pending(Dependency dependency, Model owner, int depth, Set<String> excluded, boolean estimated) {}
    public record Choice(String version, boolean estimated) {}

    private final MavenClasspathResolver repository;
    private final Map<String, Path> local;
    private final Map<Path, Model> projects;
    private final Map<String, String> locked;
    private final Model consumer;
    private final Set<String> missing;
    private final Set<String> missingInScope = new LinkedHashSet<>();
    private final Map<String, Choice> directVersions;
    private final Map<String, Choice> choices = new HashMap<>();
    private final Map<String, List<Set<String>>> visited = new HashMap<>();
    private final boolean tests;
    private final Set<Path> jars = new LinkedHashSet<>();
    private final Set<Path> sources = new LinkedHashSet<>();
    private final Set<Path> estimated = new HashSet<>();
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();

    public ModuleDependencies(MavenClasspathResolver repository, Map<String, Path> local, Map<Path, Model> projects,
                              Path module, Map<String, String> locked, Set<String> missing, boolean tests) {
        this.repository = repository;
        this.local = local;
        this.projects = projects;
        this.locked = locked;
        this.consumer = projects.get(module);
        this.tests = tests;
        this.missing = missing;
        this.directVersions = gradleDirectVersions();
        if (tests) {
            sources.add(module.resolve("src/test"));
        }
        sources.add(module);
    }

    // Gradle разрешает конфликт прямых запросов на уровне модуля до выбора его артефактов.
    // Первый встреченный запрос может относиться к более старой версии, особенно в тестах.
    private Map<String, Choice> gradleDirectVersions() {
        if (!consumer.group().equals("gradle-project")) {
            return Map.of();
        }
        Map<String, Choice> versions = new HashMap<>();
        for (Dependency dependency : consumer.dependencies()) {
            if (!tests && dependency.scope().equals("test") || dependency.version().isEmpty()
                    || dependency.group().equals("gradle-project") || locked.containsKey(dependency.moduleKey())) {
                continue;
            }
            versions.merge(dependency.moduleKey(), new Choice(dependency.version(), false), this::selectVersion);
        }
        return versions;
    }

    private Choice selectVersion(Choice current, Choice requested) {
        String left = current.version();
        String right = requested.version();
        if (left.equals(right) || current.estimated()) {
            return current;
        }
        if (left.length() > 96 || right.length() > 96
                || !NUMERIC_VERSION.matcher(left).matches() || !NUMERIC_VERSION.matcher(right).matches()) {
            // Для конкурирующих диапазонов и квалификаторов выбранная библиотека не даёт точного контракта.
            return new Choice(repository.isResolved(left) ? left : right, true);
        }
        int order = repository.compareNumbers(left, right);
        if (order == 0) {
            order = Integer.compare(left.split("\\.").length, right.split("\\.").length);
        }
        return order < 0 ? requested : current;
    }

    public ModuleClasspath.Scope resolve() {
        enqueue(consumer, 0, Set.of(), false);
        while (!queue.isEmpty()) {
            resolve(queue.removeFirst());
        }
        missing.addAll(missingInScope);
        return new ModuleClasspath.Scope(List.copyOf(jars), List.copyOf(sources), estimated, false, missingInScope);
    }

    public void enqueue(Model owner, int depth, Set<String> excluded, boolean approximate) {
        for (Dependency dependency : owner.dependencies()) {
            if (dependency.scope().equals("system") || dependency.group().contains("$")
                    || !tests && dependency.scope().equals("test")
                    || depth != 0 && (dependency.optional() || NOT_TRANSITIVE.contains(dependency.scope()))
                    || excluded.contains(dependency.moduleKey()) || excluded.contains("*:*")
                    || excluded.contains("*:" + dependency.artifact()) || excluded.contains(dependency.group() + ":*")) {
                continue;
            }
            Set<String> blocked = excluded;
            if (!dependency.exclusions().isEmpty()) {
                Set<String> merged = new HashSet<>(excluded);
                merged.addAll(dependency.exclusions());
                blocked = Set.copyOf(merged);
            }
            // Альтернативный путь до той же версии может вернуть транзитивную зависимость, исключённую на первом.
            if (newPath(dependency.key(), blocked)) {
                queue.add(new Pending(dependency, owner, depth, blocked, approximate));
            }
        }
    }

    public boolean newPath(String key, Set<String> blocked) {
        List<Set<String>> paths = visited.computeIfAbsent(key, ignored -> new ArrayList<>(1));
        for (Set<String> previous : paths) {
            if (blocked.containsAll(previous)) {
                return false;
            }
        }
        paths.removeIf(previous -> previous.containsAll(blocked));
        paths.add(blocked);
        return true;
    }

    public void resolve(Pending pending) {
        Dependency dependency = pending.dependency();
        boolean binary = dependency.type().equals("jar");
        if (!binary && !dependency.type().equals("pom")) {
            if (pending.depth() == 0) {
                missingInScope.add(dependency.display(dependency.version()));
            }
            return;
        }
        Choice choice = choices.computeIfAbsent(dependency.key(), key -> choose(pending));
        String version = choice.version();
        Path module = dependency.classifier().isEmpty() && !dependency.artifactOnly()
                ? local.get(dependency.moduleKey() + ":" + version) : null;
        if (module != null) {
            sources.add(module);
            if (pending.depth() < MAX_DEPTH) {
                enqueue(projects.get(module), pending.depth() + 1, pending.excluded(), choice.estimated());
            }
            return;
        }
        Optional<Path> jar = binary ? artifact(dependency, version, "jar") : Optional.empty();
        Optional<Path> pom = binary && dependency.artifactOnly() ? Optional.empty() : artifact(dependency, version, "pom");
        Optional<Model> model = pom.flatMap(path -> repository.model(path, 0));
        if (jar.isPresent()) {
            jars.add(jar.get());
            if (choice.estimated()) {
                estimated.add(jar.get());
            }
        }
        boolean pomOnly = dependency.classifier().isEmpty() && model.map(Model::packaging).filter("pom"::equals).isPresent();
        if (pending.depth() == 0 && jar.isEmpty() && (pom.isEmpty() || binary && !pomOnly)) {
            missingInScope.add(dependency.display(version));
        }
        if (pending.depth() < MAX_DEPTH && model.isPresent()) {
            enqueue(model.get(), pending.depth() + 1, pending.excluded(), choice.estimated());
        }
    }

    public Optional<Path> artifact(Dependency dependency, String version, String extension) {
        if (version.isEmpty()) {
            return Optional.empty();
        }
        // У дополнительных JAR общий POM с основным артефактом.
        String classifier = extension.equals(dependency.type()) ? dependency.classifier() : "";
        return repository.artifactFile(dependency.group(), dependency.artifact(), version, extension, classifier);
    }

    public Choice choose(Pending pending) {
        Dependency dependency = pending.dependency();
        String key = pending.owner().group().equals("gradle-project") ? dependency.moduleKey() : dependency.key();
        Choice direct = pending.depth() == 0 ? directVersions.get(dependency.moduleKey()) : null;
        String version = direct == null ? dependency.version() : direct.version();
        if (version.isEmpty()) {
            version = pending.owner().managed().getOrDefault(key, "");
        }
        // dependencyManagement потребителя управляет транзитивными версиями, явная прямая версия важнее BOM.
        if (pending.depth() > 0) {
            String managedKey = consumer.group().equals("gradle-project") ? dependency.moduleKey() : dependency.key();
            version = consumer.managed().getOrDefault(managedKey, version);
        }
        // Платформы testImplementation доступны только тестовым путям. Явные прямые версии сохраняются.
        if (tests && (pending.depth() > 0 || direct == null && dependency.version().isEmpty())) {
            version = consumer.testManaged().getOrDefault(dependency.moduleKey(), version);
        }
        version = locked.getOrDefault(dependency.moduleKey(), version);
        if (repository.isResolved(version)) {
            return new Choice(version, pending.estimated() || direct != null && direct.estimated());
        }
        return new Choice(repository.latestInstalled(dependency, version).orElse(""), true);
    }
}
