package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

/** Положение null в результате сортировки. Порядок между остальными значениями может быть неизвестен. */
public enum StreamNullOrder {
    FIRST,
    LAST,
    UNKNOWN;

    private static final String COMPARATOR = "java.util.Comparator";
    private static final int MAX_STEPS = 12;

    public StreamNullOrder reversed() {
        return switch (this) {
            case FIRST -> LAST;
            case LAST -> FIRST;
            case UNKNOWN -> UNKNOWN;
        };
    }

    public static StreamNullOrder of(Expression comparator) {
        Expression current = comparator;
        boolean reversed = false;
        LocalDefinitions definitions = null;
        for (int step = 0; step < MAX_STEPS; step++) {
            current = ConstantOperations.stableSource(current);
            if (current.isNameExpr()) {
                if (definitions == null) {
                    definitions = new LocalDefinitions(comparator);
                }
                current = definitions.source(current);
            }
            if (!(current instanceof MethodCallExpr call)) {
                break;
            }
            int arity = call.getArguments().size();
            String name = call.getNameAsString();
            if ((name.equals("nullsFirst") || name.equals("nullsLast")) && arity == 1
                    && LibrarySymbols.qualified(call, COMPARATOR)) {
                return name.equals("nullsFirst") != reversed ? FIRST : LAST;
            }
            if (name.equals("reverseOrder") && arity == 1 && LibrarySymbols.qualified(call, "java.util.Collections")) {
                reversed = !reversed;
                current = call.getArgument(0);
            } else if (name.equals("comparing") && arity == 2 && LibrarySymbols.qualified(call, COMPARATOR)
                    && StreamFunctions.identity(call.getArgument(0))) {
                current = call.getArgument(1);
            } else if (name.equals("reversed") && arity == 0 && call.getScope().isPresent()) {
                reversed = !reversed;
                current = call.getScope().get();
            } else if (secondary(name, arity) && call.getScope().isPresent()
                    && call.getArguments().stream().noneMatch(argument -> Nodes.unwrap(argument).isNullLiteralExpr())) {
                current = call.getScope().get();
            } else {
                break;
            }
        }
        return UNKNOWN;
    }

    public static boolean secondary(String method, int arguments) {
        return switch (method) {
            case "thenComparing" -> arguments == 1 || arguments == 2;
            case "thenComparingInt", "thenComparingDouble", "thenComparingLong" -> arguments == 1;
            default -> false;
        };
    }

    public SequenceOps.Result sorted(List<FlowValue> items) {
        if (this == UNKNOWN) {
            return null;
        }
        List<FlowValue> missing = new ArrayList<>();
        FlowValue present = null;
        for (FlowValue item : items) {
            if (item.isNull()) {
                missing.add(item);
            } else if (item.isNotNull()) {
                present = present == null ? item : present.join(item);
            } else {
                return null;
            }
        }
        List<FlowValue> sorted = new ArrayList<>(items.size());
        if (this == FIRST) {
            sorted.addAll(missing);
        }
        for (int position = missing.size(); position < items.size(); position++) {
            sorted.add(present);
        }
        if (this == LAST) {
            sorted.addAll(missing);
        }
        return SequenceOps.Result.items(Sequence.Kind.STREAM, sorted);
    }
}
