package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** Преобразования коллекций, сохраняющие количество элементов, и явная дедупликация Set.copyOf. */
public final class JdbcCollections {
    private static final Set<String> WRAPPERS = Set.of("unmodifiableList", "unmodifiableCollection",
            "unmodifiableSet", "synchronizedList", "synchronizedSet", "synchronizedCollection");

    private JdbcCollections() {
    }

    public static Optional<Expression> source(Expression value) {
        if (value instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("copyOf") && MethodCalls.isStaticCallOn(call, "java.util.List")
                || WRAPPERS.contains(call.getNameAsString()) && MethodCalls.isStaticCallOn(call, "java.util.Collections"))) {
            return Optional.of(call.getArgument(0));
        }
        if (value instanceof ObjectCreationExpr object && object.getArguments().size() == 1
                && object.getAnonymousClassBody().isEmpty()
                && (LibraryTypes.isType(object.getType(), "java.util.ArrayList")
                || LibraryTypes.isType(object.getType(), "java.util.LinkedList"))) {
            Expression input = object.getArgument(0);
            if (NumericTypes.intConstant(input).isEmpty()) {
                return Optional.of(input);
            }
        }
        return Optional.empty();
    }

    public static boolean setFactory(MethodCallExpr call) {
        return call.getNameAsString().equals("of") && MethodCalls.isStaticCallOn(call, "java.util.Set");
    }

    /** Set.copyOf удаляет дубликаты. Ширину можно узнать, если сравнение значений однозначно. */
    public static Optional<Integer> setSize(MethodCallExpr call) {
        if (!call.getNameAsString().equals("copyOf") || !MethodCalls.isStaticCallOn(call, "java.util.Set")
                || call.getArguments().size() != 1) {
            return Optional.empty();
        }
        Expression source = JdbcBatchRows.initial(call.getArgument(0));
        if (!(source instanceof MethodCallExpr elements)
                || !JdbcBatchRows.collectionFactory(elements) && !setFactory(elements)) {
            return Optional.empty();
        }
        Set<Object> unique = new HashSet<>();
        for (Expression item : elements.getArguments()) {
            if (!item.isStringLiteralExpr() && !item.isIntegerLiteralExpr() && !item.isBooleanLiteralExpr()) {
                return Optional.empty();
            }
            Object constant = ConstantValues.evaluate(item).orElse(null);
            if (constant == null) {
                return Optional.empty();
            }
            unique.add(constant);
        }
        return Optional.of(unique.size());
    }
}
