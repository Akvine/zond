package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.concurrent.WaitDependencies;

import java.util.List;
import java.util.Set;

/** От терминального ожидания через операции Mono/Flux к издателю, на который подписались. */
public final class ResponsePublishers {
    private static final Set<String> VERIFY = Set.of("verify", "verifyComplete", "verifyError", "verifyErrorMessage",
            "verifyErrorMatches", "verifyErrorSatisfies", "verifyThenAssertThat", "verifyTimeout");
    private static final Set<String> STEPS = Set.of("map", "flatMap", "flatMapMany", "filter", "handle",
            "switchIfEmpty", "cast", "ofType", "then", "thenReturn", "thenMany", "cache", "share", "single",
            "singleOrEmpty", "next", "collectList", "defaultIfEmpty", "retry", "retryWhen", "timeout",
            "doOnNext", "doOnSuccess", "doOnError", "doOnTerminate", "doFinally", "onErrorResume", "onErrorReturn",
            "onErrorMap", "subscribeOn", "publishOn", "transform", "checkpoint", "log", "contextWrite");

    private ResponsePublishers() {
    }

    /** Статический create сам не запускает сценарий. Нужен verify на той же цепочке. */
    public static boolean verifies(MethodCallExpr wait) {
        return VERIFY.contains(wait.getNameAsString()) && verifierInput(wait) != null;
    }

    public static Expression verifierInput(MethodCallExpr entry) {
        MethodCallExpr call = entry;
        for (int step = 0; step < 32; step++) {
            if (call.getNameAsString().equals("create") && !call.getArguments().isEmpty()
                    && LibrarySymbols.qualified(call, "reactor.test.StepVerifier")) {
                return call.getArgument(0);
            }
            if (!(call.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr parent)) {
                break;
            }
            call = parent;
        }
        return null;
    }

    public static List<Expression> sources(MethodCallExpr call) {
        List<Expression> known = WaitDependencies.sources(call);
        if (known != null) {
            return known;
        }
        Expression scope = call.getScope().orElse(null);
        String method = call.getNameAsString();
        if (scope != null && STEPS.contains(method) && publisher(scope)) {
            return List.of(scope);
        }
        if (method.equals("create") || method.startsWith("expect") || method.startsWith("then")
                || method.startsWith("consume") || method.equals("as") || method.startsWith("assert")) {
            Expression input = verifierInput(call);
            if (input != null) {
                return List.of(input);
            }
        }
        return null;
    }

    public static boolean publisher(Expression value) {
        String type = LocalTypes.typeOf(value).orElse("");
        return (type.equals("Mono") || type.equals("Flux"))
                && LibraryTypes.declared(value).map(written ->
                LibraryTypes.compatible(written, "reactor.core.publisher." + type))
                .orElseGet(() -> LibraryTypes.isType(value, "reactor.core.publisher." + type));
    }
}
