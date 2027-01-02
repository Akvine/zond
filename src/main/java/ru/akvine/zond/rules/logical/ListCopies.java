package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamContract;

/** Проверенный список заменён результатом преобразования, сохраняющего хотя бы один элемент. */
public final class ListCopies {
    private ListCopies() {
    }

    public static boolean preservesFirst(AssignExpr write, ListIdentity original) {
        Expression target = Nodes.unwrap(write.getTarget());
        if (write.getOperator() != AssignExpr.Operator.ASSIGN || !target.isNameExpr()
                || LocalTypes.findDeclaration(target).orElse(null) != original.root()
                || !(Nodes.unwrap(write.getValue()) instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("copyOf") && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "java.util.List")) {
            return sameName(call.getArgument(0), original);
        }
        if (!materializes(call) || !StreamContract.onStream(call)) {
            return false;
        }
        Expression current = call.getScope().orElse(null);
        for (int step = 0; current != null && step < 16; step++) {
            if (!(Nodes.unwrap(current) instanceof MethodCallExpr stage) || stage.getScope().isEmpty()) {
                return false;
            }
            current = stage.getScope().get();
            if (Evidence.named(stage, "stream", "parallelStream")) {
                return stage.getArguments().isEmpty() && sameName(current, original);
            }
            if (!preservesPresence(stage)) {
                return false;
            }
        }
        return false;
    }

    private static boolean sameName(Expression value, ListIdentity original) {
        Expression source = Nodes.unwrap(value);
        return source.isNameExpr() && LocalTypes.findDeclaration(source).orElse(null) == original.root();
    }

    private static boolean materializes(MethodCallExpr call) {
        if (call.getNameAsString().equals("toList") && call.getArguments().isEmpty()) {
            return true;
        }
        return call.getNameAsString().equals("collect") && call.getArguments().size() == 1
                && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr collector
                && collector.getArguments().isEmpty() && Evidence.named(collector, "toList", "toUnmodifiableList")
                && LibrarySymbols.qualified(collector, "java.util.stream.Collectors");
    }

    private static boolean preservesPresence(MethodCallExpr stage) {
        return switch (stage.getNameAsString()) {
            case "sorted", "distinct", "parallel", "sequential", "unordered", "map" -> true;
            case "limit", "skip" -> stage.getArguments().size() == 1 && ConstantValues.evaluate(stage.getArgument(0))
                    .filter(Number.class::isInstance).map(Number.class::cast)
                    .filter(n -> stage.getNameAsString().equals("limit") ? n.longValue() > 0 : n.longValue() == 0)
                    .isPresent();
            default -> false;
        };
    }
}
