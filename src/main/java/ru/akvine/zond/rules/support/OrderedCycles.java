package ru.akvine.zond.rules.support;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Обход по алгоритму Косарайю за O(V + E) отделяет сильносвязные компоненты.
 * Путь строим только внутри компоненты, сохраняя порядок соседей исходного графа.
 * Стек обхода явный, чтобы длинная цепочка зависимостей не исчерпала стек JVM.
 */
public final class OrderedCycles {
    public record Frame(String key, Iterator<String> edges) {}

    private final Map<String, Set<String>> edges;
    private final Map<String, String> component = new HashMap<>();
    private final Set<String> starts = new HashSet<>();

    public OrderedCycles(Map<String, Set<String>> edges) {
        this.edges = edges;
        Map<String, List<String>> parents = new HashMap<>();
        edges.forEach((source, targets) -> {
            for (String target : targets) {
                parents.computeIfAbsent(target, ignored -> new ArrayList<>()).add(source);
            }
        });
        for (String root : reverseFinishOrder()) {
            if (component.putIfAbsent(root, root) == null) {
                collectComponent(root, parents);
            }
        }
    }

    private Deque<String> reverseFinishOrder() {
        Deque<String> order = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        Deque<Frame> stack = new ArrayDeque<>();
        for (String root : edges.keySet()) {
            if (!seen.add(root)) {
                continue;
            }
            stack.push(frame(root));
            while (!stack.isEmpty()) {
                Iterator<String> targets = stack.peek().edges();
                if (!targets.hasNext()) {
                    order.push(stack.pop().key());
                    continue;
                }
                String next = targets.next();
                if (seen.add(next)) {
                    stack.push(frame(next));
                }
            }
        }
        return order;
    }

    private void collectComponent(String root, Map<String, List<String>> parents) {
        Deque<String> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            String current = stack.pop();
            for (String parent : parents.getOrDefault(current, List.of())) {
                String group = component.putIfAbsent(parent, root);
                if (group == null) {
                    stack.push(parent);
                }
                // Цикл показывается от минимального имени. Последняя дуга должна вести к нему.
                if ((group == null || group.equals(root)) && parent.compareTo(current) >= 0) {
                    starts.add(current);
                }
            }
        }
    }

    public List<String> firstFrom(String start) {
        if (!starts.contains(start)) {
            return List.of();
        }
        String group = component.get(start);
        Set<String> visited = new HashSet<>();
        Deque<Frame> stack = new ArrayDeque<>();
        stack.addLast(frame(start));
        while (!stack.isEmpty()) {
            Iterator<String> targets = stack.getLast().edges();
            if (!targets.hasNext()) {
                stack.removeLast();
                continue;
            }
            String next = targets.next();
            if (next.equals(start)) {
                return stack.stream().map(Frame::key).toList();
            }
            if (next.compareTo(start) > 0 && group.equals(component.get(next)) && visited.add(next)) {
                stack.addLast(frame(next));
            }
        }
        return List.of();
    }

    private Frame frame(String key) {
        return new Frame(key, edges.getOrDefault(key, Set.of()).iterator());
    }
}
