package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.Set;
import java.util.function.Predicate;

/** Отслеживает передачу пачки целиком. get(0), выбор одного элемента и произвольная функция обрывают доказательство. */
public final class BatchArgument {
    private static final int MAX_STEPS = 12;
    private static final Set<String> COPIES = Set.of("ArrayList", "LinkedList", "HashSet", "LinkedHashSet", "TreeSet");
    private static final Set<String> WRAPPERS = Set.of("unmodifiableList", "unmodifiableSet", "unmodifiableCollection");

    private BatchArgument() {
    }

    public static boolean matches(Expression argument, Predicate<Expression> isBatch) {
        Expression read = argument;
        Expression value = Nodes.unwrap(argument);
        for (int step = 0; step < MAX_STEPS; step++) {
            if (value.isNameExpr() && CollectionChanges.removedBefore(value, read)) {
                return false;
            }
            if (isBatch.test(value)) {
                return true;
            }
            if (value.isNameExpr()) {
                value = LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                        .map(Nodes::unwrap).orElse(null);
            } else if (value instanceof MethodCallExpr call && call.getArguments().size() == 1 && wraps(call)) {
                // Неизменяемое представление продолжает читать исходный список. Копия сохраняет прежний состав.
                if (call.getNameAsString().equals("copyOf")) {
                    read = call;
                }
                value = Nodes.unwrap(call.getArgument(0));
            } else if (value instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                    && copy.getAnonymousClassBody().isEmpty() && COPIES.contains(copy.getType().getNameAsString())
                    && LibraryTypes.isType(copy.getType(), "java.util." + copy.getType().getNameAsString())) {
                read = copy;
                value = Nodes.unwrap(copy.getArgument(0));
            } else {
                return false;
            }
            if (value == null) {
                return false;
            }
        }
        return false;
    }

    public static boolean wraps(MethodCallExpr call) {
        String method = call.getNameAsString();
        return method.equals("copyOf") && (LibrarySymbols.qualified(call, "java.util.List")
                || LibrarySymbols.qualified(call, "java.util.Set"))
                || WRAPPERS.contains(method) && LibrarySymbols.qualified(call, "java.util.Collections");
    }
}
