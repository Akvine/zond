package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.Set;

/** Доказываем, что отложенную операцию никто не запустит. Передача наружу считается возможным запуском. */
public final class LazyPipeline {
    private static final Set<String> STAGES = Set.of(
            "map", "mapToObj", "mapToLong", "mapToDouble", "mapToInt", "flatMap", "flatMapToInt",
            "flatMapToLong", "flatMapToDouble", "filter", "peek", "limit", "skip", "sorted", "boxed",
            "distinct", "sequential", "parallel", "unordered", "onClose", "takeWhile", "dropWhile",
            "asLongStream", "asDoubleStream", "mapMulti", "mapMultiToInt", "mapMultiToLong", "mapMultiToDouble");
    private static final Set<String> OPTIONAL_CALLBACKS = Set.of("orElseGet", "orElseThrow", "or", "ifPresent",
            "map", "filter", "flatMap");
    private static final Set<String> REACTIVE = Set.of("Flux", "Mono");
    private static final Set<String> REACTIVE_STAGES = Set.of(
            "map", "flatMap", "filter", "concatMap", "doOnNext", "doOnSuccess", "doOnError", "take",
            "collectList", "switchIfEmpty", "retry", "retryWhen", "repeat", "repeatWhen", "subscribeOn", "publishOn",
            "then", "cache", "share", "timeout", "hide", "onErrorComplete", "onErrorReturn", "onErrorResume",
            "onErrorMap", "doFinally", "doOnSubscribe", "doOnEach", "doOnTerminate");
    private static final int MAX_LINKS = 24;

    private LazyPipeline() {}

    public static boolean insideDormantCallback(Node node) {
        for (Node ancestor = node; ancestor != null && !(ancestor instanceof BodyDeclaration<?>);
                ancestor = ancestor.getParentNode().orElse(null)) {
            if (ancestor instanceof LambdaExpr lambda
                    && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call && dormant(call)) {
                return true;
            }
        }
        return false;
    }

    public static boolean dormant(MethodCallExpr operation) {
        String name = operation.getNameAsString();
        Expression receiver = operation.getScope().orElse(null);
        if (receiver == null || name.equals("onClose")) {
            return false;
        }
        if (name.equals("generate") && TraversalSource.origin(operation) != null) {
            return unconsumed(operation, true, MAX_LINKS);
        }
        if (OPTIONAL_CALLBACKS.contains(name)
                && LocalTypes.initialExpression(receiver) instanceof MethodCallExpr factory
                && optionalSkipsCallback(factory, name)) {
            return true;
        }
        if (!STAGES.contains(name) && !REACTIVE_STAGES.contains(name)) {
            return false;
        }
        boolean stream = STAGES.contains(name) && IterationBounds.isStream(receiver);
        if (!stream && (!REACTIVE_STAGES.contains(name) || !publisher(receiver))) {
            return false;
        }
        return unconsumed(operation, stream, MAX_LINKS);
    }

    public static boolean optionalSkipsCallback(MethodCallExpr factory, String operation) {
        String method = factory.getNameAsString();
        if (!(method.equals("of") || method.equals("ofNullable") || method.equals("empty"))) {
            return false;
        }
        if (!LibrarySymbols.on(factory, "java.util.Optional")) {
            return false;
        }
        boolean empty = method.equals("empty") || method.equals("ofNullable") && factory.getArguments().size() == 1
                && factory.getArgument(0).isNullLiteralExpr();
        return switch (operation) {
            case "orElseGet", "orElseThrow", "or" -> method.equals("of") || method.equals("ofNullable")
                    && factory.getArguments().size() == 1 && IterationUse.nonNull(factory.getArgument(0));
            case "map", "filter", "flatMap", "ifPresent" -> empty;
            default -> false;
        };
    }

    public static boolean publisher(Expression expression) {
        Expression current = expression;
        for (int step = 0; step < MAX_LINKS; step++) {
            if (current.isNameExpr() && REACTIVE.contains(current.asNameExpr().getNameAsString())) {
                return true;
            }
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return LocalTypes.typeOf(current).filter(REACTIVE::contains).isPresent();
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        return false;
    }

    public static boolean unconsumed(Expression value, boolean stream, int budget) {
        if (budget <= 0) {
            return false;
        }
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr next && next.getScope().orElse(null) == value) {
            String name = next.getNameAsString();
            if (stream && (name.equals("isParallel") || name.equals("close"))) {
                return true;
            }
            return (stream ? STAGES : REACTIVE_STAGES).contains(name) && unconsumed(next, stream, budget - 1);
        }
        if (parent instanceof ExpressionStmt statement) {
            return !(statement.getParentNode().orElse(null) instanceof LambdaExpr);
        }
        if (!(parent instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(variable).orElse(null);
        if (scope == null) {
            return false;
        }
        // Даже одно использование в return, аргументе или терминальной операции оставляет путь живым.
        for (NameExpr use : scope.findAll(NameExpr.class, n -> n.getNameAsString().equals(variable.getNameAsString()))) {
            if (use == value || LocalTypes.findDeclaration(use).filter(declaration -> declaration != variable).isPresent()
                    || !unconsumed(use, stream, budget - 1)) {
                return false;
            }
        }
        return true;
    }
}
