package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.Set;

/** Сколько первых значений в исходном порядке сортировки нужно потребителю с учётом пропущенных страниц. */
public record SortedPrefix(long required, MethodCallExpr consumer) {
    private static final Set<String> TRANSPARENT = Set.of("sequential", "parallel", "unordered", "map", "mapToInt",
            "mapToObj", "mapToLong", "mapToDouble", "asLongStream", "asDoubleStream", "boxed");
    private static final Set<String> TERMINALS = Set.of("toList", "toArray", "collect", "reduce", "forEach",
            "forEachOrdered", "count", "min", "max", "sum", "average", "summaryStatistics", "findFirst",
            "findAny", "anyMatch", "noneMatch", "allMatch");

    public static SortedPrefix find(MethodCallExpr sorted, int maxSize, int targetJava) {
        Expression input = sorted.getScope().orElse(null);
        if (input == null || !sorted.getNameAsString().equals("sorted") || sorted.getArguments().size() > 1
                || !IterationBounds.isStream(input) || IterationBounds.isSmallSource(input)
                || !DataTraversal.sortRuns(sorted, targetJava) || knownOrdering(input, sorted)
                || GuardedSize.smallSource(input, sorted)) {
            return null;
        }
        boolean firstOnly = true;
        long offset = 0;
        long end = Long.MAX_VALUE;
        MethodCallExpr next = StreamDemand.nextCall(sorted);
        for (int step = 0; next != null && step < 32; step++) {
            String name = next.getNameAsString();
            if (TERMINALS.contains(name)) {
                if (name.equals("findFirst") && !firstOnly && end == Long.MAX_VALUE) {
                    end = offset + 1;
                }
                if (end <= offset || end > maxSize) {
                    return null;
                }
                long bound = IterationBounds.upperBound(input, 16);
                return bound >= 0 && end * 2 >= bound ? null : new SortedPrefix(end, next);
            }
            firstOnly &= name.equals("sequential") || name.equals("parallel");
            if ((name.equals("skip") || name.equals("limit")) && next.getArguments().size() == 1) {
                long n = IterationBounds.nonNegative(next.getArgument(0));
                if (n < 0 || n > Long.MAX_VALUE - offset) {
                    return null;
                }
                if (name.equals("skip")) {
                    offset += n;
                    if (offset >= maxSize) {
                        return null;
                    }
                } else {
                    end = Math.min(end, offset + n);
                }
            } else if (!TRANSPARENT.contains(name)) {
                // Фильтр до limit может потребовать весь вход. После limit граница сохраняется.
                if (end == Long.MAX_VALUE || !TraversalSource.stage(name)) {
                    return null;
                }
            }
            next = StreamDemand.nextCall(next);
        }
        return null;
    }

    /** У range и обхода дерева уже есть порядок. Произвольный компаратор его может изменить. */
    public static boolean knownOrdering(Expression input, MethodCallExpr sorted) {
        if (!sorted.getArguments().isEmpty()) {
            Expression comparator = LocalTypes.initialExpression(sorted.getArgument(0));
            if (!(comparator instanceof MethodCallExpr factory) || !factory.getArguments().isEmpty()
                    || !factory.getNameAsString().equals("naturalOrder") && !factory.getNameAsString().equals("reverseOrder")
                    || !LibrarySymbols.on(factory, "java.util.Comparator")) {
                return false;
            }
        }
        Expression current = input;
        for (int step = 0; step < 16; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return false;
            }
            String name = call.getNameAsString();
            current = call.getScope().orElseThrow();
            if (name.equals("stream") || name.equals("parallelStream")) {
                return naturalTree(current);
            }
            if (name.equals("range") || name.equals("rangeClosed")) {
                return LibrarySymbols.on(call, "java.util.stream.IntStream")
                        || LibrarySymbols.on(call, "java.util.stream.LongStream");
            }
            if (name.equals("sorted")) {
                return call.getArguments().isEmpty();
            }
            if (!name.equals("filter") && !name.equals("skip") && !name.equals("limit") && !name.equals("distinct")
                    && !name.equals("sequential") && !name.equals("parallel") && !name.equals("boxed")) {
                return false;
            }
        }
        return false;
    }
    /** TreeSet(SortedSet) наследует компаратор, в отличие от TreeSet(Collection). */
    public static boolean naturalTree(Expression value) {
        Expression current = value;
        for (int step = 0; step < 8; step++) {
            Expression base = LocalTypes.initialExpression(current);
            if (base instanceof ObjectCreationExpr tree) {
                return naturalTree(tree);
            }
            if (!(base instanceof MethodCallExpr call) || call.getArguments().isEmpty()
                    || !LibrarySymbols.on(call, "java.util.Collections")) {
                break;
            }
            switch (call.getNameAsString()) {
                case "unmodifiableSet", "synchronizedSet", "checkedSet", "unmodifiableSortedSet",
                        "unmodifiableNavigableSet", "synchronizedSortedSet", "synchronizedNavigableSet" ->
                    current = call.getArgument(0);
                default -> {
                    return false;
                }
            }
        }
        return false;
    }

    public static boolean naturalTree(Node declaration) {
        return declaration instanceof VariableDeclarator variable
                && variable.getInitializer().orElse(null) instanceof ObjectCreationExpr tree
                && naturalTree(tree) && !ConstantValues.isReassigned(variable);
    }

    public static boolean naturalTree(ObjectCreationExpr tree) {
        return tree.getAnonymousClassBody().isEmpty() && LibraryTypes.compatible(tree.getType(), "java.util.TreeSet")
                && (tree.getArguments().isEmpty() || tree.getArguments().size() == 1
                && LibraryTypes.declared(tree.getArgument(0)).filter(type ->
                LibraryTypes.compatible(type, "java.util.Collection") || LibraryTypes.compatible(type, "java.util.Set")
                        || LinearSources.listType(type)).isPresent());
    }
}
