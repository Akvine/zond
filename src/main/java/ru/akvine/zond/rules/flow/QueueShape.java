package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.algorithms.QueueTypes;

import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/** Реализация и предел очереди относятся к объекту. Передаются всем его псевдонимам в куче. */
public record QueueShape(String type, int capacity) {
    private static final int UNKNOWN_CAPACITY = -1;
    private static final int UNBOUNDED = Integer.MAX_VALUE;

    public static Sequence construct(ObjectCreationExpr creation, List<FlowValue> inputs,
                                     Function<Expression, Sequence> sequenceOf) {
        String type = QueueTypes.implementation(creation);
        if (type.isEmpty()) {
            return null;
        }
        Sequence contents = switch (inputs.size()) {
            case 1 -> sequenceOf.apply(creation.getArgument(0));
            case 3 -> sequenceOf.apply(creation.getArgument(2));
            default -> null;
        };
        boolean copy = contents != null && contents.collection();
        if (!copy && !startsEmpty(type, creation, inputs)) {
            return null;
        }
        int capacity = UNBOUNDED;
        if (QueueTypes.bounded(type) && !inputs.isEmpty() && (!copy || inputs.size() == 3)) {
            FlowValue limit = inputs.getFirst();
            capacity = limit.isConstant() && limit.min() > 0 && limit.min() <= Integer.MAX_VALUE
                    ? (int) limit.min() : UNKNOWN_CAPACITY;
        }
        QueueShape shape = new QueueShape(type, capacity);
        List<FlowValue> values = copy ? contents.values() : List.of();
        if (values.size() > 1 && (shape.priority() || contents.unordered())) {
            values = Collections.nCopies(values.size(), FlowValue.unknown());
        }
        Sequence.Kind kind = type.equals("LinkedList") || type.equals("Stack")
                ? Sequence.Kind.LIST : Sequence.Kind.QUEUE;
        return new Sequence(kind, values, List.of(), shape);
    }

    private static boolean startsEmpty(String type, ObjectCreationExpr creation, List<FlowValue> inputs) {
        if (inputs.isEmpty()) {
            return true;
        }
        if (inputs.size() != 1) {
            return inputs.size() == 2 && (type.equals("ArrayBlockingQueue") || QueueTypes.priority(type));
        }
        Expression arg = creation.getArgument(0);
        if (inputs.getFirst().numeric() || type.equals("ArrayBlockingQueue")) {
            return true;
        }
        String name = LocalTypes.typeOf(arg).orElse("");
        return name.equals("int") || name.equals("Integer")
                || QueueTypes.priority(type) && (arg.isLambdaExpr() || arg.isMethodReferenceExpr()
                || name.equals("Comparator") || arg.isMethodCallExpr() && arg.asMethodCallExpr().getScope()
                .map(Object::toString).filter("Comparator"::equals).isPresent());
    }

    public boolean priority() {
        return QueueTypes.priority(type);
    }

    public boolean stack() {
        return type.equals("Stack");
    }

    public boolean rejectsNull() {
        return QueueTypes.rejectsNull(type);
    }

    public boolean knownLimit() {
        return capacity != UNKNOWN_CAPACITY;
    }
}
