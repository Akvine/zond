package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Операция, которая действительно вызывает функцию. У Collections.sort источник находится в аргументе. */
public record DataTraversal(MethodCallExpr operation, Expression input, Kind kind) {
    private static final Set<String> EXTREMA = Set.of("min", "max");

    public enum Kind {
        ELEMENT, SORT, EXTREMUM, COLLECT, REDUCE
    }

    public static DataTraversal consumer(MethodCallExpr call, Expression argument, int targetJava) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        if (count == 0 || call.getArgument(count - 1) != argument && !name.equals("reduce")
                && !name.equals("collect")) {
            return null;
        }
        if (name.equals("generate") && count == 1 && TraversalSource.origin(call) != null
                && !LazyPipeline.unconsumed(call, true, 24)) {
            return new DataTraversal(call, call, Kind.ELEMENT);
        }
        if (name.equals("sort") || name.equals("parallelSort")) {
            if (count == 1 && name.equals("sort") && receiver != null && isList(receiver)) {
                return new DataTraversal(call, receiver, Kind.SORT);
            }
            if ((count == 2 || count == 4) && LibrarySymbols.on(call, "java.util.Arrays")
                    || count == 2 && name.equals("sort") && LibrarySymbols.on(call, "java.util.Collections")) {
                return new DataTraversal(call, call.getArgument(0), Kind.SORT);
            }
            return null;
        }
        if (EXTREMA.contains(name) && count == 2 && LibrarySymbols.on(call, "java.util.Collections")) {
            return new DataTraversal(call, call.getArgument(0), Kind.EXTREMUM);
        }
        if (receiver == null || !IterationBounds.isStream(receiver)) {
            return null;
        }
        if (name.equals("collect") && (count == 1 || count == 3 && call.getArgument(1) == argument)) {
            return new DataTraversal(call, receiver, Kind.COLLECT);
        }
        if (name.equals("reduce") && (count == 1 || count >= 2 && call.getArgument(1) == argument)) {
            return new DataTraversal(call, receiver, Kind.REDUCE);
        }
        if (count == 1 && EXTREMA.contains(name)) {
            return new DataTraversal(call, receiver, Kind.EXTREMUM);
        }
        if (count == 1 && name.equals("sorted") && sortRuns(call, targetJava)) {
            return new DataTraversal(call, receiver, Kind.SORT);
        }
        return null;
    }

    public static boolean isList(Expression receiver) {
        if (receiver instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("subList") && call.getArguments().size() == 2) {
                return call.getScope().filter(LinearSources::isList).isPresent();
            }
            return call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays");
        }
        return LinearSources.isList(receiver);
    }

    /** В последовательном потоке известный размер позволяет count() пропустить и сортировку. */
    public static boolean sortRuns(MethodCallExpr sorted, int targetJava) {
        if (LazyPipeline.dormant(sorted)) {
            return false;
        }
        if (targetJava > 0 && targetJava < 9) {
            return true;
        }
        Boolean parallel = null;
        MethodCallExpr next = StreamDemand.nextCall(sorted);
        for (int step = 0; next != null && step < 32; step++) {
            String name = next.getNameAsString();
            if (name.equals("count") && next.getArguments().isEmpty()) {
                TraversalSource source = TraversalSource.before(sorted, parallel, targetJava);
                return source == null || !source.sized() || source.parallel();
            }
            if (!TraversalSource.keepsSize(name, targetJava)) {
                break;
            }
            if (name.equals("parallel") || name.equals("sequential")) {
                parallel = name.equals("parallel");
            }
            next = StreamDemand.nextCall(next);
        }
        return true;
    }

    public boolean small() {
        if (kind == Kind.SORT && operation.getArguments().size() == 4) {
            long left = IterationBounds.nonNegative(operation.getArgument(1));
            long right = IterationBounds.nonNegative(operation.getArgument(2));
            if (left >= 0 && right >= left && IterationBounds.isSmallBound(right - left)) {
                return true;
            }
        }
        return IterationBounds.isSmallSource(input) || GuardedSize.smallSource(input, operation);
    }
}
