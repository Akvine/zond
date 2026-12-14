package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.Set;
import lombok.experimental.UtilityClass;

@UtilityClass
public class ReactiveFacts {
    private static final Set<String> TEMPLATES = Set.of("ReactiveMongoTemplate", "R2dbcEntityTemplate");
    private static final Set<String> PUBLISHERS = Set.of("Mono", "Flux");

    private static final Set<String> REPOSITORIES = Set.of(
            "ReactiveCrudRepository",
            "ReactiveMongoRepository",
            "R2dbcRepository",
            "ReactiveSortingRepository",
            "ReactiveCassandraRepository");
    private static final Set<String> OPERATORS = Set.of(
            "map",
            "flatMap",
            "flatMapMany",
            "filter",
            "timeout",
            "doOnNext",
            "doOnError",
            "doOnSuccess",
            "doFinally",
            "switchIfEmpty",
            "retry",
            "retryWhen",
            "publishOn",
            "subscribeOn",
            "then",
            "thenReturn",
            "onErrorResume",
            "onErrorComplete",
            "onErrorReturn");

    public boolean repository(Review scan, MethodCallExpr call) {
        String type = receiverType(call);
        return REPOSITORIES.contains(type)
                || scan.classes()
                        .find(type)
                        .filter(t -> t.getExtendedTypes().stream()
                                .anyMatch(parent -> REPOSITORIES.contains(parent.getNameAsString())))
                        .isPresent();
    }

    public boolean reactiveWrite(Review scan, MethodCallExpr call) {
        return named(call, "save", "saveAll", "delete", "deleteAll", "deleteById", "insert", "update", "remove")
                && (repository(scan, call) || TEMPLATES.contains(receiverType(call)));
    }

    public boolean returnsPublisher(MethodDeclaration method) {
        return PUBLISHERS.contains(LocalTypes.typeName(method.getType()));
    }

    public boolean source(Review scan, MethodCallExpr call) {
        return reactiveWrite(scan, call)
                || named(call, "findById", "findAll", "existsById") && repository(scan, call)
                || named(
                                call,
                                "fromRunnable",
                                "defer",
                                "fromCallable",
                                "just",
                                "empty",
                                "error",
                                "fromIterable",
                                "range")
                        && PUBLISHERS.contains(receiver(call))
                || named(call, "bodyToMono", "bodyToFlux", "toBodilessEntity")
                        && inside(call)
                                .anyMatch(c -> named(c, "post", "get", "put", "delete", "patch")
                                        && "WebClient".equals(receiverType(c)));
    }

    public boolean operator(MethodCallExpr c) {
        return OPERATORS.contains(c.getNameAsString());
    }

    public boolean publisher(Review scan, Expression expression) {
        Expression expr = expression;
        for (int i = 0; i < 12; i++) {
            if (expr instanceof MethodCallExpr call) {
                if (source(scan, call)) {
                    return true;
                }
                if (!operator(call) || call.getScope().isEmpty()) {
                    return scan.mayReturnPublisher(call)
                            && target(scan, call)
                                    .filter(ReactiveFacts::returnsPublisher)
                                    .isPresent();
                }
                expr = call.getScope().get();
            } else {
                if (LocalTypes.typeOf(expr).filter(t -> PUBLISHERS.contains(t)).isPresent()) {
                    return true;
                }
                Expression init = LocalTypes.findInitializer(expr).orElse(null);
                if (init == null || init == expr) {
                    return false;
                }
                expr = init;
            }
        }
        return false;
    }

    public boolean onPublisher(Review scan, MethodCallExpr call) {
        return call.getScope().filter(e -> publisher(scan, e)).isPresent();
    }
}
