package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Реальные альтернативы адреса — декартово произведение маршрутов класса и метода. */
public final class MappedRoutes {
    private MappedRoutes() {
    }

    public static Optional<AnnotationExpr> type(MethodDeclaration method) {
        return method.getParentNode().filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast).flatMap(Mappings::find);
    }

    public static List<RoutePath> paths(MethodDeclaration method, AnnotationExpr mapping) {
        return paths(method, mapping, null);
    }

    public static List<RoutePath> paths(MethodDeclaration method, AnnotationExpr mapping, ProjectClasses classes) {
        List<String> prefixes = type(method).map(start -> Mappings.pathKeys(start, classes)).orElse(List.of(""));
        return paths(prefixes, Mappings.pathKeys(mapping, classes));
    }

    /** Для вариантов одной формы PathPattern.compareTo выбирает лексикографически первый подходящий. */
    public static Optional<RoutePath> missing(List<RoutePath> alternatives, String name) {
        Map<String, List<RoutePath>> candidates = new HashMap<>();
        for (RoutePath path : alternatives) {
            if (path.problem().isEmpty() && !Mappings.dynamic(path.path())) {
                candidates.computeIfAbsent(path.shape(), ignored -> new ArrayList<>()).add(path);
            }
        }
        for (RoutePath path : alternatives) {
            if (!path.problem().isEmpty() || Mappings.dynamic(path.path()) || path.contains(name)) {
                continue;
            }
            boolean unreachable = candidates.get(path.shape()).stream()
                    .anyMatch(other -> other.path().compareTo(path.path()) < 0 && other.covers(path));
            if (!unreachable) {
                return Optional.of(path);
            }
        }
        return Optional.empty();
    }

    public static List<RoutePath> paths(List<String> prefixes, List<String> methods) {
        if ((long) prefixes.size() * methods.size() > 4096) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String prefix : prefixes) {
            for (String method : methods) {
                result.add(RoutePath.join(prefix, method));
            }
        }
        return result.stream().map(RoutePath::parse).toList();
    }
}
