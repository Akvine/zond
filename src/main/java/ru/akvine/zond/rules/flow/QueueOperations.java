package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.algorithms.QueueTypes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Точные эффекты для коротких очередей. Для кучи известен размер, но не порядок вставки при чтении. */
public final class QueueOperations {
    private static final Set<String> STRICT = Set.of(
            "remove", "removeFirst", "removeLast", "element", "getFirst", "getLast",
            "pop", "firstElement", "lastElement");
    private static final Set<String> OPTIONAL = Set.of(
            "poll", "pollFirst", "pollLast", "peek", "peekFirst", "peekLast");
    private static final Set<String> DRAIN = Set.of(
            "remove", "removeFirst", "removeLast", "pop", "poll", "pollFirst", "pollLast",
            "take", "takeFirst", "takeLast");

    private QueueOperations() {
    }

    public record Failure(FlowAnalysis.Kind kind, String exception, String reason) {
    }

    public static boolean requiresElement(String name) {
        return STRICT.contains(name) || name.equals("peek");
    }

    public static Failure failure(MethodCallExpr call, Sequence receiver, List<FlowValue> args, Sequence input) {
        String op = call.getNameAsString();
        QueueShape shape = receiver == null ? null : receiver.queue();
        boolean single = QueueTypes.inserts(op) && !args.isEmpty();
        boolean bulk = op.equals("addAll") && args.size() == 1 && input != null && input.collection();
        if ((single && args.getFirst().isNull() || bulk && input.values().stream().anyMatch(FlowValue::isNull))
                && (shape != null ? shape.rejectsNull()
                : call.getScope().filter(QueueTypes::rejectsNull).isPresent())) {
            return new Failure(FlowAnalysis.Kind.QUEUE_NULL, "NullPointerException",
                    op + "() передаёт null в очередь, которая запрещает пустые ссылки");
        }
        if (shape == null) {
            return null;
        }
        int count = receiver.values().size();
        if (args.isEmpty() && count == 0 && (STRICT.contains(op) || shape.stack() && op.equals("peek"))) {
            boolean stack = shape.stack() && (op.equals("peek") || op.equals("pop"));
            return new Failure(stack ? FlowAnalysis.Kind.STACK_EMPTY : FlowAnalysis.Kind.QUEUE_EMPTY,
                    stack ? "EmptyStackException" : "NoSuchElementException",
                    "На этом пути " + shape.type() + " пуст, метод " + op + "() требует хотя бы один элемент");
        }
        if (shape.knownLimit() && (bulk || single && (op.startsWith("add") || op.equals("push")))) {
            int amount = bulk ? input.values().size() : 1;
            if (count + amount > shape.capacity()) {
                return new Failure(FlowAnalysis.Kind.QUEUE_CAPACITY, "IllegalStateException",
                        "В " + shape.type() + " свободно " + (shape.capacity() - count)
                                + " мест. Вызов " + op + "() пытается добавить " + amount
                                + (bulk && count < shape.capacity() ? " элементов и может изменить очередь частично" : ""));
            }
        }
        return null;
    }

    public static Containers.Result apply(Sequence source, MethodCallExpr call, List<FlowValue> args, Sequence bulk) {
        String op = call.getNameAsString();
        if (args.isEmpty() && source.queue().stack() && op.equals("removeAllElements")) {
            return new Containers.Result(FlowValue.unknown(), source.replacing(List.of()), true);
        }
        if (args.isEmpty() && (STRICT.contains(op) || OPTIONAL.contains(op) || DRAIN.contains(op))) {
            return read(source, call, op);
        }
        if (op.equals("addAll") && args.size() == 1) {
            if (bulk == null || !bulk.collection()) {
                return null;
            }
            List<FlowValue> items = bulk.values();
            return insert(source, op, bulk.unordered() && items.size() > 1
                    ? Collections.nCopies(items.size(), FlowValue.unknown()) : items);
        }
        if (args.size() == 1 && QueueTypes.inserts(op) && !op.equals("transfer") && !op.equals("tryTransfer")) {
            return insert(source, op, args);
        }
        return null;
    }

    private static Containers.Result read(Sequence source, MethodCallExpr call, String op) {
        QueueShape shape = source.queue();
        if (source.values().isEmpty()) {
            return OPTIONAL.contains(op) && !shape.stack()
                    ? new Containers.Result(FlowValue.nullValue("очередь пуста", call), null, false) : null;
        }
        boolean last = op.endsWith("Last") || op.equals("lastElement")
                || shape.stack() && (op.equals("pop") || op.equals("peek"));
        FlowValue value = last ? source.values().getLast() : source.values().getFirst();
        if (!DRAIN.contains(op)) {
            return new Containers.Result(value, null, false);
        }
        List<FlowValue> values = new ArrayList<>(source.values());
        if (last) {
            values.removeLast();
        } else {
            values.removeFirst();
        }
        return new Containers.Result(value, source.replacing(values), true);
    }

    private static Containers.Result insert(Sequence source, String op, List<FlowValue> added) {
        QueueShape shape = source.queue();
        int count = source.values().size() + added.size();
        if (count > Sequence.LIMIT || !shape.knownLimit()) {
            return null;
        }
        if (count > shape.capacity()) {
            return op.startsWith("offer") ? new Containers.Result(FlowValue.number(0, 0), null, false) : null;
        }
        boolean prepend = op.endsWith("First") || op.equals("push") && !shape.stack();
        List<FlowValue> values = new ArrayList<>(count);
        values.addAll(prepend ? added : source.values());
        values.addAll(prepend ? source.values() : added);
        if (shape.priority() && count > 1) {
            Collections.fill(values, FlowValue.notNull("элемент очереди с приоритетом", null));
        }
        FlowValue result = switch (op) {
            case "push" -> shape.stack() ? added.getFirst() : FlowValue.unknown();
            case "add", "offer", "offerFirst", "offerLast" -> FlowValue.number(1, 1);
            case "addAll" -> added.isEmpty() ? FlowValue.number(0, 0) : FlowValue.number(1, 1);
            default -> FlowValue.unknown();
        };
        return new Containers.Result(result, source.replacing(values), true);
    }
}
