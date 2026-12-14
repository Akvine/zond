package ru.akvine.zond.rules.support;

import ru.akvine.zond.models.AnalysisRun;
import com.github.javaparser.ast.Node;

import java.util.*;
import java.util.function.Function;

/** Кратчайшее найденное кольцо для каждой ещё не отмеченной вершины. */
public final class DependencyCycles {
    private DependencyCycles() {}
    public record Cycle<K,E>(List<K> path, E last) {}

    public static <K,E> List<Cycle<K,E>> find(Map<K,List<E>> edges, Function<E,K> target,
                                               Function<E,Node> site, int minimum) {
        List<Cycle<K,E>> result = new ArrayList<>();
        Set<K> reported = new HashSet<>();
        for (K start : edges.keySet()) {
            if (reported.contains(start)) {
                continue;
            }
            ArrayDeque<List<K>> queue = new ArrayDeque<List<K>>();
            queue.add(List.of(start));
            Set<K> visited = new HashSet<>();
            visited.add(start);
            search: while (!queue.isEmpty()) {
                List<K> path = queue.removeFirst();
                for (E edge : edges.getOrDefault(path.getLast(), List.of())) {
                    K next = target.apply(edge);
                    if (next.equals(start) && path.size() >= minimum) {
                        ArrayList<K> ring = new ArrayList<>(path);
                        ring.add(start);
                        result.add(new Cycle<>(List.copyOf(ring),edge));
                        reported.addAll(path);
                        break search;
                    }
                    if (!edges.containsKey(next) || visited.contains(next)) {
                        continue;
                    }
                    if (visited.size() >= 256 || path.size() >= 24) {
                        AnalysisRun.limit(site.apply(edge),"глубина графа зависимостей");
                        continue;
                    }
                    visited.add(next);
                    ArrayList<K> route = new ArrayList<>(path);
                    route.add(next);
                    queue.add(route);
                }
            }
        }
        return result;
    }
}
