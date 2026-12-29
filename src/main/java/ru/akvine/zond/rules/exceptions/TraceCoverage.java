package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.exceptions.ExceptionCauses.Path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Накапливает достижимые переходы без записи полного стека. От выхода без причины идём назад
 * только по этим переходам. Запись на соседней ветке не защищает рассматриваемый путь.
 */
public final class TraceCoverage {
    private final Map<Path, List<Path>> previous = new HashMap<>();
    private final Map<Path, MethodCallExpr> messages = new HashMap<>();
    private final Deque<Path> unhandled = new ArrayDeque<>();

    public void connect(Path from, Path to) {
        previous.computeIfAbsent(to, unused -> new ArrayList<>()).add(from);
    }

    public void exit(Path current) {
        if (current.escape() == null || !current.escape().thrown().saved()) {
            unhandled.addLast(current);
        }
    }

    public void message(Path current, MethodCallExpr call) {
        messages.put(current, call);
    }

    public List<MethodCallExpr> uncovered() {
        if (messages.isEmpty() || unhandled.isEmpty()) {
            return List.of();
        }
        Set<Path> seen = new HashSet<>();
        Set<MethodCallExpr> gaps = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!unhandled.isEmpty()) {
            Path current = unhandled.removeFirst();
            if (!seen.add(current)) {
                continue;
            }
            MethodCallExpr site = messages.get(current);
            if (site != null) {
                gaps.add(site);
            }
            unhandled.addAll(previous.getOrDefault(current, List.of()));
        }
        return gaps.stream().sorted(Comparator.comparing(call -> call.getBegin().orElseThrow())).toList();
    }
}
