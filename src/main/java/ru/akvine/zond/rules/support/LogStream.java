package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Элементы строкового потока, захваченные переменные лямбд и явные части результата. */
public final class LogStream {
    private static final String STREAM = "java.util.stream.Stream";
    private static final Set<String> STAGES = Set.of("map", "flatMap", "filter", "peek", "distinct", "limit",
            "skip", "sorted", "takeWhile", "dropWhile", "parallel", "unordered", "sequential");
    private static final int MAX_STEPS = 16;

    private LogStream() {
    }

    public static Optional<List<Expression>> inputs(MethodCallExpr call) {
        String name = call.getNameAsString();
        if ((name.equals("of") || name.equals("ofNullable") || name.equals("concat")) && LibrarySymbols.on(call, STREAM)) {
            return Optional.of(call.getArguments());
        }
        if (name.equals("stream") && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Arrays")) {
            return Optional.of(List.of(call.getArgument(0)));
        }
        if (call.getScope().isEmpty() || call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        Expression scope = call.getScope().get();
        Expression first = Nodes.unwrap(call.getArgument(0));
        if (name.equals("collect") && first instanceof MethodCallExpr collector
                && collector.getNameAsString().equals("joining")
                && LibrarySymbols.on(collector, "java.util.stream.Collectors")) {
            List<Expression> parts = new ArrayList<>(collector.getArguments());
            parts.add(scope);
            return Optional.of(parts);
        }
        if (name.equals("reduce") && standardStream(scope, false)) {
            List<Expression> parts = new ArrayList<>();
            parts.add(scope);
            if (call.getArguments().size() >= 2) {
                parts.add(first);
            }
            for (Expression argument : call.getArguments()) {
                if (argument instanceof LambdaExpr lambda) {
                    lambda.getExpressionBody().ifPresent(parts::add);
                }
            }
            return Optional.of(parts);
        }
        if (!(name.equals("map") || name.equals("flatMap")) || !standardStream(scope, false)) {
            return Optional.empty();
        }
        if (first instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("lines")
                && reference.getScope().toString().equals("String") && LibraryTypes.imported(call, "java.lang.String", "String")) {
            return Optional.of(List.of());
        }
        // Параметр лямбды связан с входным потоком через Taint.sourceOfLambdaParameter.
        if (first instanceof LambdaExpr lambda && lambda.getExpressionBody().isPresent()) {
            return Optional.of(List.of(lambda.getExpressionBody().get()));
        }
        return Optional.empty();
    }

    public static boolean stringParameter(NameExpr name) {
        if (!(LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda)
                || !(lambda.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getScope().isEmpty()) {
            return false;
        }
        return standardStream(call.getScope().get(), true);
    }

    public static boolean standardStream(Expression source, boolean requireString) {
        Expression current = LocalTypes.initialExpression(source);
        for (int step = 0; step < MAX_STEPS && current instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if ((name.equals("of") || name.equals("ofNullable")) && LibrarySymbols.on(call, STREAM)) {
                return !requireString || !call.getArguments().isEmpty() && call.getArguments().stream()
                        .allMatch(value -> LocalTypes.typeOf(value).filter("String"::equals).isPresent());
            }
            if (name.equals("lines") || name.equals("splitAsStream")) {
                return SeparatedText.of(call) != null;
            }
            if (name.equals("stream") && !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Arrays")) {
                Expression array = LocalTypes.initialExpression(call.getArgument(0));
                return !requireString || array instanceof MethodCallExpr split && SeparatedText.of(split) != null;
            }
            if (!STAGES.contains(name) || call.getScope().isEmpty()
                    || requireString && (name.equals("map") || name.equals("flatMap"))) {
                break;
            }
            current = LocalTypes.initialExpression(call.getScope().get());
        }
        return !requireString && LibraryTypes.isType(source, STREAM);
    }
}
