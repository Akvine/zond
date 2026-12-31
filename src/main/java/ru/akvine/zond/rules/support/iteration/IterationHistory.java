package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.IteratorChecks.Kind;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Упорядочивает только обращения к итераторам и изменения их источников в одном методе. */
public final class IterationHistory {
    private final ListEffects effects;
    private final Set<Node> indirectSizeChanges = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final int MAX_HISTORY = 64;
    private final Map<Node, Deque<MethodCallExpr>> actions = new IdentityHashMap<>();
    private final Map<IterationOrigin, Deque<MethodCallExpr>> writes = new HashMap<>();
    private final Set<IterationOrigin> incomplete = new HashSet<>();
    private final Map<MethodCallExpr, Node> writers = new IdentityHashMap<>();
    private final Set<Node> truncated = Collections.newSetFromMap(new IdentityHashMap<>());

    public IterationHistory(ListEffects effects) {
        this.effects = effects;
    }

    public static boolean writes(MethodCallExpr call) {
        return ListMutation.structural(call);
    }

    public void recordWrite(MethodCallExpr call) {
        for (ListMutation change : effects.changes(call)) {
            if (!ListMutation.iteratorChange(change.operation())) {
                continue;
            }
            if (change.changesSize() && change.operation() != call) {
                indirectSizeChanges.add(call);
            }
            Expression storage = ListStorage.iterationSource(change.receiver());
            record(writes, incomplete, IterationView.of(storage).origin(), call);
        }
    }

    /** Проверка hasNext относится к окну. Версия итератора относится ко всему исходному списку. */
    public static IterationOrigin origin(IterationCursor cursor) {
        if (cursor.creation() != null && cursor.creation().getScope().isPresent() && !cursor.enumeration()) {
            Expression receiver = cursor.creation().getScope().get();
            Expression backing = ListStorage.iterationSource(receiver);
            if (backing != receiver) {
                return IterationView.of(backing).origin();
            }
        }
        return cursor.view().origin();
    }

    private <K> void record(Map<K, Deque<MethodCallExpr>> index, Set<K> dropped, K key, MethodCallExpr call) {
        Deque<MethodCallExpr> history = index.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        if (history.size() >= MAX_HISTORY) {
            writers.remove(history.removeFirst());
            dropped.add(key);
        }
        history.addLast(call);
    }

    public boolean invalidPosition(IterationCursor cursor, MethodCallExpr call) {
        return cursor.invalidStart(sizeAtCreation(cursor, call));
    }

    public Kind check(IterationCursor cursor, MethodCallExpr use) {
        Kind result = classify(cursor, use);
        record(actions, truncated, cursor.key(), use);
        if (result == null && cursor.view() != null
                && (use.getNameAsString().equals("remove") || use.getNameAsString().equals("add"))) {
            // Изменение через итератор обновляет его собственное состояние, но инвалидирует соседние позиции.
            writers.put(use, cursor.key());
            record(writes, incomplete, origin(cursor), use);
        }
        return result;
    }

    private Kind classify(IterationCursor cursor, MethodCallExpr use) {
        IterationState state = new IterationState(cursor, sizeAtCreation(cursor, use));
        if (truncated.contains(cursor.key()) || repeated(cursor, use)) {
            state.forget();
        }
        Deque<MethodCallExpr> previous = actions.get(cursor.key());
        if (previous != null) {
            for (MethodCallExpr action : previous) {
                if (sameExecution(action, use)) {
                    state.apply(action, use);
                }
            }
        }
        MethodCallExpr changed = lastChange(cursor, use);
        boolean invalidated = changed != null && !cursor.view().concurrent()
                && IterationGuards.earlier(cursor.creation(), changed)
                && !Branches.guardedBeforeOnNormalPath(changed, use);
        if (invalidated && use.getNameAsString().equals("next") && emptiedSlice(cursor, changed)) {
            return IterationGuards.available(cursor, use, changed, changed, false) ? null : Kind.NEXT;
        }
        return state.problem(use, changed, invalidated);
    }

    /** Итератор AbstractList.SubList проверяет остаток окна до обращения к итератору исходного списка. */
    public boolean emptiedSlice(IterationCursor cursor, MethodCallExpr write) {
        if (!write.getNameAsString().equals("clear") || write.getScope().isEmpty()
                || cursor.creation() == null || cursor.creation().getScope().isEmpty()) {
            return false;
        }
        LocalDefinitions local = effects.definitions(Nodes.invocationOwner(write).orElse(write));
        ListStorage input = ListStorage.of(cursor.creation().getScope().get(), local);
        if (input.slice() == null || input.layout() != ListStorage.Layout.LINKED
                && input.layout() != ListStorage.Layout.VECTOR) {
            return false;
        }
        return input.slice() == ListStorage.of(write.getScope().get(), local).slice();
    }

    private static boolean repeated(IterationCursor cursor, MethodCallExpr use) {
        Node loop = Nodes.enclosingLoop(use).orElse(null);
        return loop != null && (cursor.creation() == null || !Nodes.isInside(cursor.creation(), loop));
    }

    private MethodCallExpr lastChange(IterationCursor cursor, MethodCallExpr use) {
        if (cursor.view() == null) {
            return null;
        }
        Deque<MethodCallExpr> history = writes.get(origin(cursor));
        if (history == null) {
            return null;
        }
        Iterator<MethodCallExpr> previous = history.descendingIterator();
        while (previous.hasNext()) {
            MethodCallExpr write = previous.next();
            if (writers.get(write) != cursor.key() && sameExecution(write, use) && !Branches.areExclusive(write, use)
                    && cursor.view().origin().unchanged(cursor.creation(), write)) {
                return write;
            }
        }
        return null;
    }

    private Integer sizeAtCreation(IterationCursor cursor, MethodCallExpr use) {
        if (cursor.view() == null || cursor.creation() == null || !sameExecution(cursor.creation(), use)) {
            return null;
        }
        IterationOrigin root = cursor.view().origin();
        Deque<MethodCallExpr> changes = writes.get(root);
        Integer size = incomplete.contains(root) ? null : cursor.view().size();
        if (changes == null) {
            return size;
        }
        for (MethodCallExpr change : changes) {
            if (!writes(change) && !indirectSizeChanges.contains(change)
                    || !IterationGuards.earlier(change, cursor.creation()) || !sameExecution(change, use)
                    || Branches.areExclusive(change, use)) {
                continue;
            }
            if (Branches.guardedBeforeOnNormalPath(change, use)) {
                size = null;
            } else if (change.getNameAsString().equals("clear")) {
                size = 0;
            } else if (size != null && writers.containsKey(change)) {
                size += change.getNameAsString().equals("add") ? 1 : -1;
            } else if (size != null && change.getNameAsString().equals("add")
                    && change.getScope().flatMap(LocalTypes::typeOf).filter(IterationHistory::listType).isPresent()) {
                size++;
            } else {
                size = null;
            }
        }
        return size;
    }

    private static boolean listType(String name) {
        return switch (name) {
            case "List", "LinkedList", "ArrayList", "Vector", "CopyOnWriteArrayList" -> true;
            default -> false;
        };
    }

    private static boolean sameExecution(Node event, Node site) {
        return Nodes.enclosingCallable(event).orElse(null) == Nodes.enclosingCallable(site).orElse(null)
                && event.findAncestor(LambdaExpr.class).orElse(null) == site.findAncestor(LambdaExpr.class).orElse(null);
    }
}
