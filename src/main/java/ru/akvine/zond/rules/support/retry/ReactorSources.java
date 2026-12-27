package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PublisherTypes;
import ru.akvine.zond.rules.support.ReactiveExecution;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TaskInterleavings;

import java.util.Set;

/** Различает одно значение Mono, повторно подключаемый Flux и сторонние fluent API. */
public final class ReactorSources {
    public enum Stream {
        MONO, FLUX, UNKNOWN
    }

    public enum FutureSource {
        EXISTING, FACTORY, UNKNOWN
    }

    private static final String PUBLISHERS = "reactor.core.publisher.";
    private static final Set<String> FUTURES = Set.of("CompletableFuture", "CompletionStage");

    private ReactorSources() {
    }

    public static Stream stream(Review scan, Expression expression) {
        Expression current = expression;
        for (int step = 0; current != null && step < 32; step++) {
            current = Nodes.unwrap(current);
            if (!(current instanceof MethodCallExpr call)) {
                if (named(current, PUBLISHERS + "Mono")) {
                    return Stream.MONO;
                }
                if (named(current, PUBLISHERS + "Flux")) {
                    return Stream.FLUX;
                }
                Type type = LibraryTypes.declared(current).orElse(null);
                if (type != null && !type.isVarType()) {
                    return stream(type);
                }
                current = ReactiveExecution.initializer(current);
                continue;
            }
            if (scan.mayReturnPublisher(call)) {
                MethodDeclaration producer = Evidence.target(scan, call).orElse(null);
                if (producer != null) {
                    return stream(producer.getType());
                }
            }
            if (Evidence.named(call, "bodyToMono", "bodyToFlux", "toBodilessEntity") && ReactiveFacts.source(scan, call)) {
                return Evidence.named(call, "bodyToFlux") ? Stream.FLUX : Stream.MONO;
            }
            Expression scope = call.getScope().orElse(null);
            if (scope == null) {
                return Stream.UNKNOWN;
            }
            if (Evidence.named(call, "flux", "flatMapMany", "thenMany", "expand", "expandDeep", "repeat", "repeatWhen")) {
                return PublisherTypes.publisher(scope) ? Stream.FLUX : Stream.UNKNOWN;
            }
            if (Evidence.named(call, "next", "single", "last", "collectList", "then", "count", "hasElements")) {
                return PublisherTypes.publisher(scope) ? Stream.MONO : Stream.UNKNOWN;
            }
            current = scope;
        }
        return Stream.UNKNOWN;
    }

    private static Stream stream(Type type) {
        if (LibraryTypes.isType(type, PUBLISHERS + "Mono")) {
            return Stream.MONO;
        }
        if (LibraryTypes.isType(type, PUBLISHERS + "Flux")) {
            return Stream.FLUX;
        }
        return Stream.UNKNOWN;
    }

    public static boolean named(Expression scope, String qualifiedName) {
        String name = qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
        if (scope instanceof NameExpr simple) {
            return simple.getNameAsString().equals(name) && LibraryTypes.declared(simple).isEmpty()
                    && LibraryTypes.imported(simple, qualifiedName, name);
        }
        return scope.isFieldAccessExpr() && qualifiedName.equals(scope.toString());
    }

    public static boolean factory(MethodCallExpr call, String owner) {
        return call.getScope().filter(scope -> named(Nodes.unwrap(scope), owner)).isPresent();
    }

    public static boolean shared(Review scan, MethodCallExpr operator) {
        if (Evidence.named(operator, "share")) {
            return stream(scan, operator.getScope().orElse(null)) != Stream.FLUX;
        }
        if (!Evidence.named(operator, "cache")) {
            return false;
        }
        if (operator.getArguments().isEmpty()) {
            return true;
        }
        Expression duration = Nodes.unwrap(operator.getArgument(0));
        if (operator.getArguments().size() >= 3 && operator.getArgument(1) instanceof LambdaExpr ttl) {
            duration = ReactorCallbacks.body(ttl);
            if (duration == null) {
                return true;
            }
        }
        if (duration instanceof FieldAccessExpr field && field.getNameAsString().equals("ZERO")
                && named(field.getScope(), "java.time.Duration")) {
            return false;
        }
        return !(duration instanceof MethodCallExpr factory && factory(factory, "java.time.Duration")
                && factory.getNameAsString().startsWith("of") && factory.getArguments().size() == 1
                && ConstantValues.evaluate(factory.getArgument(0)).filter(Number.class::isInstance)
                .map(Number.class::cast).map(Number::longValue).filter(value -> value == 0).isPresent());
    }

    public static FutureSource future(Review scan, MethodCallExpr factory) {
        if (!Evidence.named(factory, "fromFuture", "fromCompletionStage") || factory.getArguments().isEmpty()
                || !factory(factory, PUBLISHERS + "Mono")) {
            return FutureSource.UNKNOWN;
        }
        Expression value = Nodes.unwrap(factory.getArgument(0));
        for (int i = 0; i < 10; i++) {
            if (value.isMethodReferenceExpr()) {
                return FutureSource.FACTORY;
            }
            if (value instanceof LambdaExpr lambda) {
                Expression supplied = TaskInterleavings.composedStage(lambda).map(Nodes::unwrap).orElse(null);
                if (supplied == null) {
                    return FutureSource.UNKNOWN;
                }
                if (supplied.isNameExpr() || supplied.isFieldAccessExpr()) {
                    Node variable = LocalTypes.findDeclaration(supplied).orElse(null);
                    if (variable == null) {
                        return FutureSource.UNKNOWN;
                    }
                    if (!Nodes.isInside(variable, lambda)) {
                        return FutureSource.EXISTING;
                    }
                }
                return FutureSource.FACTORY;
            }
            String type = LocalTypes.typeOf(value).orElse("");
            if (FUTURES.contains(type)) {
                return FutureSource.EXISTING;
            }
            if (value instanceof MethodCallExpr call) {
                Expression result = result(scan, call);
                if (result != null && (result.isLambdaExpr() || result.isMethodReferenceExpr())) {
                    value = result;
                    continue;
                }
                if (type.equals("Supplier") || call.getNameAsString().endsWith("Supplier")) {
                    return FutureSource.UNKNOWN;
                }
                if (scan.mayReturnPublisher(call)) {
                    return FutureSource.UNKNOWN;
                }
                return FutureSource.EXISTING;
            }
            Expression initializer = ReactiveExecution.initializer(value);
            if (initializer == null) {
                return FutureSource.UNKNOWN;
            }
            value = initializer;
        }
        return FutureSource.UNKNOWN;
    }

    public static boolean publisherFactory(MethodCallExpr call) {
        return factory(call, PUBLISHERS + "Mono") || factory(call, PUBLISHERS + "Flux");
    }

    /** Единственный результат локального метода без выбора во время выполнения. */
    public static Expression result(Review scan, MethodCallExpr call) {
        MethodDeclaration method = Evidence.target(scan, call).orElse(null);
        if (method == null || method.getBody().isEmpty()) {
            return null;
        }
        BlockStmt body = method.getBody().get();
        if (body.getStatements().size() != 1 || !(body.getStatement(0) instanceof ReturnStmt result)) {
            return null;
        }
        return result.getExpression().map(Nodes::unwrap).orElse(null);
    }
}
