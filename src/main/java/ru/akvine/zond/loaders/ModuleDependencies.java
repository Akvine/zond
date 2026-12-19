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

/** Разрешение в ширину для одного потребителя. Выбранная версия не зависит от порядка обхода соседних модулей. */
public final class ModuleDependencies {
    private static final int MAX_DEPTH = 15;
    private static final Set<String> NOT_TRANSITIVE = Set.of("test", "provided", "system");

    public record Pending(Dependency dependency, Model owner, int depth, Set<String> excluded, boolean estimated) {}
    public record Choice(String version, boolean estimated) {}

    private final MavenClasspathResolver repository;
    private final Map<String, Path> local;
    private final Map<Path, Model> projects;
    private final Map<String, String> locked;
    private final Model consumer;
    private final Set<String> missing;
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
        if (tests) {
            sources.add(module.resolve("src/test"));
        }
        sources.add(module);
    }

    public ModuleClasspath.Scope resolve() {
        enqueue(consumer, 0, Set.of(), false);
        while (!queue.isEmpty()) {
            resolve(queue.removeFirst());
        }
        return new ModuleClasspath.Scope(List.copyOf(jars), List.copyOf(sources), estimated);
    }

    public void enqueue(Model owner, int depth, Set<String> excluded, boolean approximate) {
        for (Dependency dependency : owner.dependencies()) {
            if (dependency.scope().equals("system") || dependency.group().contains("$")
                    || !tests && dependency.scope().equals("test")
                    || depth != 0 && (dependency.optional() || NOT_TRANSITIVE.contains(dependency.scope()))
                    || excluded.contains(dependency.key()) || excluded.contains("*:*")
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
        Choice choice = choices.computeIfAbsent(dependency.key(), key -> choose(pending));
        String version = choice.version();
        Path module = local.get(dependency.key() + ":" + version);
        if (module != null) {
            sources.add(module);
            if (pending.depth() < MAX_DEPTH) {
                enqueue(projects.get(module), pending.depth() + 1, pending.excluded(), choice.estimated());
            }
            return;
        }
        Optional<Path> jar = artifact(dependency, version, "jar");
        Optional<Path> pom = artifact(dependency, version, "pom");
        Optional<Model> model = pom.flatMap(path -> repository.model(path, 0));
        if (dependency.type().equals("jar") && jar.isPresent()) {
            jars.add(jar.get());
            if (choice.estimated()) {
                estimated.add(jar.get());
            }
        }
        if (pending.depth() == 0 && jar.isEmpty() && (pom.isEmpty() || dependency.type().equals("jar")
                && model.map(Model::packaging).filter("pom"::equals).isEmpty())) {
            missing.add(dependency.key() + (version.isEmpty() ? "" : ":" + version));
        }
        if (pending.depth() < MAX_DEPTH && model.isPresent()) {
            enqueue(model.get(), pending.depth() + 1, pending.excluded(), choice.estimated());
        }
    }

    public Optional<Path> artifact(Dependency dependency, String version, String extension) {
        if (version.isEmpty()) {
            return Optional.empty();
        }
        return repository.artifactFile(dependency.group(), dependency.artifact(), version, extension);
    }

    public Choice choose(Pending pending) {
        Dependency dependency = pending.dependency();
        String key = dependency.key();
        String version = dependency.version();
        if (version.isEmpty()) {
            version = pending.owner().managed().getOrDefault(key, "");
        }
        // dependencyManagement потребителя управляет транзитивными версиями, явная прямая версия важнее BOM.
        if (pending.depth() > 0) {
            version = consumer.managed().getOrDefault(key, version);
        }
        version = locked.getOrDefault(key, version);
        if (repository.isResolved(version)) {
            return new Choice(version, pending.estimated());
        }
        return new Choice(repository.latestInstalled(dependency, version).orElse(""), true);
    }
}
