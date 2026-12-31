package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * История одной настройки на одном объекте SQL-запроса. После исполнения настройки сохраняются.
 * Setter после чтения может повлиять на следующее чтение в том же цикле, если объект жил до входа.
 */
public final class QuerySettingHistory {
    private static final int MAX_EVENTS = 256;
    private static final Comparator<Event> ORDER = Comparator.comparing(event -> event.call().getEnd().orElseThrow());

    private final Node receiver;
    private final List<Event> events = new ArrayList<>();
    private boolean incomplete;

    public enum Action {
        SET, CLEAR, EXECUTE
    }

    public record Event(MethodCallExpr call, Action action) {
    }

    public record Use(MethodCallExpr setting, MethodCallExpr execution, boolean carried) {
    }

    public QuerySettingHistory(Node receiver) {
        this.receiver = receiver;
    }

    public void add(MethodCallExpr call, Action action) {
        if (events.size() >= MAX_EVENTS || call.getEnd().isEmpty()) {
            incomplete = true;
        } else if (!ConstantValues.isUnreachable(call, null)) {
            events.add(new Event(call, action));
        }
    }

    public List<Use> uses() {
        if (incomplete || events.size() < 2) {
            return List.of();
        }
        events.sort(ORDER);
        Map<Node, Event> last = new IdentityHashMap<>();
        for (Event event : events) {
            if (event.action() != Action.EXECUTE) {
                Loops.enclosingIteration(event.call()).ifPresent(loop -> last.put(loop, event));
            }
        }
        Event current = null;
        List<Use> uses = new ArrayList<>();
        for (Event event : events) {
            if (event.action() != Action.EXECUTE) {
                current = event;
                continue;
            }
            MethodCallExpr execution = event.call();
            if (reaches(current, execution)) {
                uses.add(new Use(current.call(), execution, false));
            }
            Node loop = Loops.enclosingIteration(execution).orElse(null);
            if (loop == null || Nodes.isInside(receiver, loop)
                    || current != null && Nodes.isInside(current.call(), loop)) {
                continue;
            }
            Event previous = last.get(loop);
            if (reaches(previous, execution) && !Loops.endsIteration(previous.call())) {
                uses.add(new Use(previous.call(), execution, true));
            }
        }
        return uses;
    }

    public static boolean reaches(Event event, MethodCallExpr execution) {
        if (event == null || event.action() != Action.SET || Branches.areExclusive(event.call(), execution)) {
            return false;
        }
        return Nodes.isInside(event.call(), execution) || QueryOptions.dominates(event.call(), execution);
    }
}
