package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Реестр обработчиков одного запуска. В группу попадают методы, которые Spring может выбрать для одного запроса. */
public final class RouteRegistry {
    private final Map<Key, List<Handler>> byRoute = new HashMap<>();
    private final Modules modules;
    private final ProjectClasses classes;
    private final boolean standardParser;

    public record Key(String shape, String verb, Set<String> consumes, Set<String> produces, String version,
                      int parameters, int headers, boolean test) {
    }

    public record Handler(String name, SourceFile file, MethodDeclaration method, RoutePath path,
                          Set<String> alternatives, RouteConditions original, RouteConditions normalized) {
    }

    public record Conflict(Handler current, Handler previous, String verb) {
        public boolean atStartup() {
            return previous.alternatives().equals(current.alternatives())
                    && previous.original().equals(current.original());
        }
    }

    public RouteRegistry(List<SourceFile> files) {
        modules = Modules.of(files);
        classes = ProjectClasses.of(files);
        standardParser = files.stream().filter(file -> !ExecutionSources.test(file))
                .flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .noneMatch(call -> call.getNameAsString().equals("setVersionParser"));
    }

    public Optional<Conflict> register(SourceFile file, String name, MethodDeclaration method,
                                        AnnotationExpr annotation) {
        Optional<AnnotationExpr> type = MappedRoutes.type(method);
        RouteConditions defaults = type.isEmpty() ? RouteConditions.EMPTY
                : RouteConditions.of(type.get(), classes).orElse(null);
        RouteConditions local = RouteConditions.of(annotation, classes).orElse(null);
        if (defaults == null || local == null) {
            return Optional.empty();
        }
        RouteConditions original = defaults.include(local);
        RouteConditions normalized = original.normalized(standardParser);
        List<RoutePath> paths = MappedRoutes.paths(method, annotation, classes);
        Set<String> alternatives = paths.stream().map(RoutePath::path).collect(Collectors.toSet());
        Conflict best = null;
        for (RoutePath path : paths) {
            if (!path.problem().isEmpty() || path.path().contains("${") || path.path().contains("#{")) {
                continue;
            }
            Handler current = new Handler(name, file, method, path, alternatives, original, normalized);
            for (String verb : verbs(normalized)) {
                best = register(current, verb, best);
            }
        }
        return Optional.ofNullable(best);
    }

    private Set<String> verbs(RouteConditions conditions) {
        return conditions.methods().isEmpty() ? Set.of("*") : new TreeSet<>(conditions.methods());
    }

    private Conflict register(Handler current, String verb, Conflict found) {
        RouteConditions match = current.normalized();
        Key key = new Key(current.path().shape(), verb, match.consumes(), match.produces(), match.version(),
                match.params().size(), match.headers().size(), ExecutionSources.test(current.file()));
        List<Handler> peers = byRoute.computeIfAbsent(key, ignored -> new ArrayList<>());
        if (found == null || !found.atStartup()) {
            for (Handler peer : peers) {
                if (peer.method() != current.method() && !modules.areSeparate(peer.file().path(), current.file().path())
                        && peer.normalized().samePriority(match) && peer.path().overlaps(current.path())) {
                    Conflict conflict = new Conflict(current, peer, verb);
                    if (conflict.atStartup()) {
                        found = conflict;
                        break;
                    }
                    if (found == null) {
                        found = conflict;
                    }
                }
            }
        }
        peers.add(current);
        return found;
    }
}
