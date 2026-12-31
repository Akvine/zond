package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.ListStorage.Layout;

/** Только доказанные случаи, когда операция не меняет ни данные, ни версию списка. */
public final class ListContents {
    private ListContents() {
    }

    public static boolean mayResize(MethodCallExpr call, ListStorage storage) {
        if (call.getNameAsString().equals("trimToSize")) {
            return true;
        }
        if (call.getArguments().size() != 1) {
            return false;
        }
        Integer requested = IterationView.number(call.getArgument(0));
        if (requested == null) {
            return true;
        }
        if (storage.layout() == Layout.VECTOR || requested <= 0) {
            return requested > 0;
        }
        if (storage.value() instanceof ObjectCreationExpr created && untouched(storage, call)) {
            if (created.getArguments().isEmpty()) {
                return requested > 10;
            }
            if (created.getArguments().size() == 1) {
                Expression argument = created.getArgument(0);
                Integer allocated = IterationView.number(argument);
                if (allocated == null) {
                    allocated = initialSize(argument);
                }
                if (allocated != null && requested <= allocated) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Для нижней границы ёмкости пригодны только операции с точно известной длиной результата. */
    public static Integer initialSize(Expression argument) {
        Expression current = Nodes.unwrap(argument);
        for (int step = 0; step < 8; step++) {
            if (current instanceof ObjectCreationExpr nested && nested.getArguments().size() == 1
                    && nested.getAnonymousClassBody().isEmpty() && LinearSources.listType(nested.getType())) {
                current = Nodes.unwrap(nested.getArgument(0));
                continue;
            }
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)) {
                break;
            }
            if (Evidence.named(call, "boxed", "parallel", "sequential", "toList", "sorted")
                    && call.getScope().isPresent()) {
                current = Nodes.unwrap(call.getScope().get());
                continue;
            }
            if (call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.List")) {
                return IterationView.of(call).size();
            }
            if (Evidence.named(call, "range", "rangeClosed") && call.getArguments().size() == 2
                    && LibrarySymbols.on(call, "java.util.stream.IntStream")) {
                Integer first = IterationView.number(call.getArgument(0));
                Integer end = IterationView.number(call.getArgument(1));
                if (first != null && end != null) {
                    long count = (long) end - first + (call.getNameAsString().equals("rangeClosed") ? 1 : 0);
                    return (int) Math.max(0, Math.min(Integer.MAX_VALUE, count));
                }
            }
            break;
        }
        return null;
    }

    public static boolean knownNoChange(MethodCallExpr call, ListStorage target) {
        if (!Evidence.named(call, "remove", "removeElement", "retainAll") || call.getArguments().size() != 1
                || !(target.value() instanceof ObjectCreationExpr copy) || copy.getArguments().size() != 1) {
            return false;
        }
        Expression expected = Nodes.unwrap(call.getArgument(0));
        Expression source = Nodes.unwrap(copy.getArgument(0));
        Expression original = LocalTypes.initialExpression(source);
        if (call.getNameAsString().equals("retainAll")) {
            if (!IterationOrigin.of(original).equals(IterationOrigin.of(LocalTypes.initialExpression(expected)))) {
                return false;
            }
            return untouched(target, call) && untouched(ListStorage.of(expected, new LocalDefinitions(call)), call);
        }
        if (expected instanceof MethodCallExpr boxed && boxed.getNameAsString().equals("valueOf")
                && boxed.getArguments().size() == 1 && (LibrarySymbols.on(boxed, "java.lang.Integer")
                || LibrarySymbols.on(boxed, "java.lang.Long"))) {
            expected = boxed.getArgument(0);
        } else if (call.getNameAsString().equals("remove") && !expected.isStringLiteralExpr()
                && LocalTypes.typeOf(expected).filter(name -> name.equals("Integer") || name.equals("Long")
                || name.equals("String")).isEmpty()) {
            return false;
        }
        for (int step = 0; step < 8 && source instanceof ObjectCreationExpr inner
                && inner.getAnonymousClassBody().isEmpty() && LinearSources.listType(inner.getType())
                && inner.getArguments().size() == 1; step++) {
            source = Nodes.unwrap(inner.getArgument(0));
        }
        Object key = ConstantValues.evaluate(expected).orElse(null);
        return key != null && absent(LocalTypes.initialExpression(source), key) && untouched(target, call);
    }

    public static boolean absent(Expression input, Object key) {
        Expression current = input;
        for (int step = 0; step < 8 && current instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "boxed", "toList", "distinct", "sorted", "stream", "filter", "limit", "skip")
                    && call.getScope().isPresent()) {
                current = LocalTypes.initialExpression(call.getScope().get());
                continue;
            }
            if (call.getNameAsString().equals("of") && (LibrarySymbols.on(call, "java.util.List")
                    || LibrarySymbols.on(call, "java.util.Set") || LibrarySymbols.on(call, "java.util.stream.Stream"))) {
                return call.getArguments().stream().allMatch(item -> ConstantValues.evaluate(item)
                        .filter(value -> !value.equals(key)).isPresent());
            }
            if (key instanceof Long number && Evidence.named(call, "range", "rangeClosed")
                    && call.getArguments().size() == 2 && (LibrarySymbols.on(call, "java.util.stream.IntStream")
                    || LibrarySymbols.on(call, "java.util.stream.LongStream"))) {
                Object first = ConstantValues.evaluate(call.getArgument(0)).orElse(null);
                Object end = ConstantValues.evaluate(call.getArgument(1)).orElse(null);
                return first instanceof Long low && number < low || end instanceof Long high
                        && (number > high || call.getNameAsString().equals("range") && number.equals(high));
            }
            break;
        }
        return false;
    }

    public static boolean untouched(ListStorage storage, MethodCallExpr call) {
        Node owner = Nodes.invocationOwner(call).orElse(null);
        if (owner == null || !Nodes.isInside(storage.value(), owner)) {
            return false;
        }
        LocalDefinitions definitions = new LocalDefinitions(owner);
        for (MethodCallExpr earlier : owner.findAll(MethodCallExpr.class)) {
            if (earlier == call || !Evidence.between(storage.value(), earlier, call)) {
                continue;
            }
            if (ListMutation.candidate(earlier) && earlier.getScope().isPresent()
                    && ListStorage.of(earlier.getScope().get(), definitions).root().equals(storage.root())) {
                return false;
            }
            if (!ListStorage.wrapper(earlier)) {
                for (Expression argument : earlier.getArguments()) {
                    if (ListStorage.of(argument, definitions).root().equals(storage.root())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }
}
