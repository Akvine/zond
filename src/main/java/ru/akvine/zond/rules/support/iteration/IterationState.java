package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.iteration.IteratorChecks.Kind;

/** Локальное состояние до обращения к итератору. null означает неизвестную границу в этом направлении. */
public final class IterationState {
    private enum Last {
        NONE, NEXT, PREVIOUS, UNKNOWN
    }

    private final IterationCursor cursor;
    private Integer before;
    private Integer after;
    private Last last;
    private Node movement;
    private boolean stopped;

    public IterationState(IterationCursor cursor, Integer size) {
        this.cursor = cursor;
        if (cursor.startsAtEnd()) {
            before = size;
            after = 0;
        } else {
            before = cursor.start();
            after = size != null && before != null ? size - before : null;
        }
        last = cursor.creation() == null ? Last.UNKNOWN : Last.NONE;
        stopped = cursor.invalidStart(size);
    }

    public void forget() {
        before = null;
        after = null;
        last = Last.UNKNOWN;
    }

    public void apply(MethodCallExpr event, MethodCallExpr use) {
        if (stopped || Branches.areExclusive(event, use)) {
            return;
        }
        movement = event;
        if (Branches.guardedBeforeOnNormalPath(event, use)) {
            forget();
            return;
        }
        String method = event.getNameAsString();
        if (mutation(method) != null || empty(method)) {
            stopped = true;
            return;
        }
        switch (method) {
            case "next", "nextElement" -> {
                before = plus(before, 1);
                after = plus(after, -1);
                last = Last.NEXT;
            }
            case "previous" -> {
                before = plus(before, -1);
                after = plus(after, 1);
                last = Last.PREVIOUS;
            }
            case "add" -> {
                before = plus(before, 1);
                last = Last.NONE;
            }
            case "remove" -> {
                if (last == Last.NEXT) {
                    before = plus(before, -1);
                } else if (last == Last.PREVIOUS) {
                    after = plus(after, -1);
                } else {
                    forget();
                }
                last = Last.NONE;
            }
            case "forEachRemaining" -> {
                before = before == null || after == null ? null : before + after;
                after = 0;
                last = Last.UNKNOWN;
            }
            default -> {
                // set() заменяет значение и не сбрасывает право на повторную замену.
            }
        }
    }

    private static Integer plus(Integer value, int delta) {
        return value == null ? null : value + delta;
    }

    private boolean empty(String method) {
        return (method.equals("next") || method.equals("nextElement")) && Integer.valueOf(0).equals(after)
                || method.equals("previous") && Integer.valueOf(0).equals(before);
    }

    public Kind problem(MethodCallExpr use, Node write, boolean invalidated) {
        String method = use.getNameAsString();
        if (stopped || method.equals("forEachRemaining")) {
            return null;
        }
        if (invalidated) {
            return Kind.INVALIDATED;
        }
        if (method.equals("set") || method.equals("add") || method.equals("remove")) {
            return mutation(method);
        }
        boolean backwards = method.equals("previous");
        Integer available = backwards ? before : after;
        if (available != null && available > 0) {
            return null;
        }
        if (available == null && (backwards && last == Last.NEXT || !backwards && last == Last.PREVIOUS)) {
            return null;
        }
        boolean first = movement == null && (backwards ? cursor.startsAtEnd() : Integer.valueOf(0).equals(cursor.start()));
        if (IterationGuards.available(cursor, use, movement, write, first)) {
            return null;
        }
        if (cursor.enumeration()) {
            return Kind.ENUMERATION;
        }
        return backwards ? Kind.PREVIOUS : Kind.NEXT;
    }

    private Kind mutation(String method) {
        if (!method.equals("remove") && !method.equals("set") && !method.equals("add")) {
            return null;
        }
        IterationView.Kind kind = cursor.view() == null ? IterationView.Kind.NORMAL : cursor.view().kind();
        if (kind == IterationView.Kind.READ_ONLY || kind == IterationView.Kind.SNAPSHOT
                || kind == IterationView.Kind.FIXED && !cursor.list()) {
            return Kind.UNSUPPORTED;
        }
        if (!method.equals("add") && last == Last.NONE) {
            return Kind.STATE;
        }
        if (kind == IterationView.Kind.FIXED && !method.equals("set")) {
            return Kind.UNSUPPORTED;
        }
        return null;
    }
}
