package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** insert сдвигает часть справа от позиции вставки, delete и replace — часть после изменяемого диапазона. */
public record BufferEdit(MethodCallExpr call, Expression receiver, Expression index, boolean insertion, Cost cost,
                         Expression measuredEnd) {
    private static final Set<String> SEQUENCES = Set.of("String", "StringBuilder", "StringBuffer", "CharSequence");
    private static final Set<String> BUFFERS = Set.of("StringBuilder", "StringBuffer");

    public enum Cost {
        PREFIX, MIDDLE, POSSIBLE
    }

    public static BufferEdit find(MethodCallExpr call, boolean insertion) {
        String name = call.getNameAsString();
        int arguments = call.getArguments().size();
        if (call.getScope().isEmpty() || !candidate(name, arguments, insertion)) {
            return null;
        }
        Expression buffer = Snapshot.receiver(call);
        if (buffer == null || !LibraryTypes.matches(buffer, BUFFERS)) {
            return null;
        }
        Expression first = Nodes.unwrap(call.getArgument(0));
        Expression position = first;
        if (name.equals("insert")) {
            if (empty(call) || selfInsert(call, buffer) || chainedInsert(call)) {
                return null;
            }
        } else if (name.equals("delete") || name.equals("replace")) {
            position = Nodes.unwrap(call.getArgument(1));
        }
        BufferPosition end = BufferPosition.of(position);
        if (name.equals("delete") && end.widthFrom(first) <= 0
                || name.equals("replace") && !changesWidth(call, insertion, end.widthFrom(first))) {
            return null;
        }
        // При удалении из хвоста сдвиг ограничен. При вставке сохранённый до цикла
        // индекс исходного конца может отставать от текущей длины на каждой итерации.
        Expression measuredEnd = end.atTail(buffer) ? end.base() : null;
        if (measuredEnd != null && !insertion) {
            return null;
        }
        Cost cost = cost(first, LocalTypes.initialExpression(position), buffer);
        return new BufferEdit(call, buffer, first, insertion, cost, measuredEnd);
    }

    public static boolean candidate(String name, int arguments, boolean insertion) {
        return switch (name) {
            case "insert" -> insertion && (arguments == 2 || arguments == 4);
            case "deleteCharAt" -> !insertion && arguments == 1;
            case "delete" -> !insertion && arguments == 2;
            case "replace" -> arguments == 3;
            default -> false;
        };
    }

    public static boolean empty(MethodCallExpr call) {
        if (ConstantValues.evaluate(call.getArgument(1)).filter(""::equals).isPresent()) {
            return true;
        }
        if (call.getArguments().size() == 2) {
            return AccumulatorLoop.isKnownEmpty(call.getArgument(1));
        }
        long end = IterationBounds.nonNegative(call.getArgument(3));
        return end == 0 || end > 0 && end == IterationBounds.nonNegative(call.getArgument(2))
                && LibraryTypes.matches(call.getArgument(1), SEQUENCES);
    }

    public static boolean selfInsert(MethodCallExpr call, Expression buffer) {
        Expression text = Nodes.unwrap(call.getArgument(1));
        return call.getArguments().size() == 2 && (Snapshot.same(text, buffer)
                || text instanceof MethodCallExpr conversion && conversion.getNameAsString().equals("toString")
                && conversion.getScope().filter(scope -> Snapshot.same(scope, buffer)).isPresent());
    }

    public static boolean chainedInsert(MethodCallExpr operation) {
        Expression scope = operation.getScope().map(Nodes::unwrap).orElse(null);
        return scope instanceof MethodCallExpr call && call.getNameAsString().equals("insert")
                && (call.getArguments().size() == 2 || call.getArguments().size() == 4) && !empty(call)
                && IterationBounds.nonNegative(call.getArgument(0)) == 0;
    }

    public static boolean changesWidth(MethodCallExpr call, boolean insertion, long removed) {
        if (removed < 0) {
            return false;
        }
        return ConstantValues.evaluate(call.getArgument(2)).filter(String.class::isInstance)
                .map(String.class::cast).map(String::length)
                .filter(width -> insertion ? width > removed : width < removed).isPresent();
    }

    public static boolean length(Expression value, Expression buffer) {
        return Nodes.unwrap(value) instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty() && call.getScope().filter(scope -> Snapshot.same(scope, buffer)).isPresent();
    }

    public static Cost cost(Expression first, Expression position, Expression buffer) {
        if (IterationBounds.nonNegative(first) == 0) {
            return Cost.PREFIX;
        }
        if (IterationBounds.nonNegative(position) > 0) {
            return Cost.MIDDLE;
        }
        if (position instanceof BinaryExpr split && length(LocalTypes.initialExpression(split.getLeft()), buffer)
                && (split.getOperator() == BinaryExpr.Operator.DIVIDE && IterationBounds.nonNegative(split.getRight()) > 1
                || split.getOperator() == BinaryExpr.Operator.SIGNED_RIGHT_SHIFT
                && IterationBounds.nonNegative(split.getRight()) > 0)) {
            return Cost.MIDDLE;
        }
        return Cost.POSSIBLE;
    }
}
